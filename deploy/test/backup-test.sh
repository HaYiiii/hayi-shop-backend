#!/usr/bin/env bash
# shellcheck disable=SC2016 # the single-quoted $VARS expand inside the containers, on purpose
# Tests deploy/backup.sh and deploy/restore.sh on a local compose stack (BE #221): one run backs up the database and
# the uploaded files with one timestamp and leaves SeaweedFS running; a restore brings back both, as they were; a
# database-only restore leaves the files alone; a failed file copy keeps no partial file and restarts SeaweedFS;
# rotation deletes only our own old files. Needs only Docker; runs in CI (job "Deploy scripts") and locally:
#
#   deploy/test/backup-test.sh
set -euo pipefail

here="$(cd "$(dirname "$0")" && pwd)"
work="$(mktemp -d)"
curl_image='curlimages/curl:8.17.0@sha256:935d9100e9ba842cdb060de42472c7ca90cfe9a7c96e4dacb55e79e560b3ff40'
net='hayi-backup-test_default'
bucket='hayi-private'

# The compose wrapper the scripts use; HAYI_TEST_FAIL_RUN=1 makes `run` fail, as a broken copy would.
cat > "$work/dc.sh" <<EOF
#!/usr/bin/env bash
if [ "\${HAYI_TEST_FAIL_RUN:-0}" = 1 ] && [ "\${1:-}" = run ]; then
	echo "stand-in failure of: \$*" >&2
	exit 1
fi
# HAYI_TEST_START_DURING_RUN=1 starts SeaweedFS as the copy begins, as a deploy's "up -d" would.
if [ "\${HAYI_TEST_START_DURING_RUN:-0}" = 1 ] && [ "\${1:-}" = run ]; then
	docker compose -f "$here/backup-compose.yaml" start seaweedfs >/dev/null
fi
exec docker compose -f "$here/backup-compose.yaml" "\$@"
EOF
chmod +x "$work/dc.sh"
dc="$work/dc.sh"
export HAYI_DEPLOY_DC="$dc"

cleanup() {
	"$dc" down -v --remove-orphans >/dev/null 2>&1 || true
	rm -rf "$work"
}
trap cleanup EXIT

failures=0
pass() { echo "PASS  $1"; }
fail() { echo "FAIL  $1" >&2; failures=$((failures + 1)); }
check() { # name, expected, actual
	if [ "$2" = "$3" ]; then pass "$1"; else fail "$1 (expected '$2', got '$3')"; fi
}

sql() {
	"$dc" exec -T mysql sh -c 'MYSQL_PWD="$MYSQL_ROOT_PASSWORD" exec mysql -uroot -N -B "$MYSQL_DATABASE"' <<< "$1"
}
s3() { # curl args against SeaweedFS with the dev keys; prints the body, then the HTTP status
	docker run --rm --network "$net" "$curl_image" -s -w '%{http_code}' --aws-sigv4 'aws:amz:us-east-1:s3' \
		--user 'hayi_s3_dev:hayi_s3_dev_secret' "$@"
}
put() { s3 -X PUT --data-binary "$2" "http://seaweedfs:8333/$bucket/$1" >/dev/null; }
object() { # retries a 5xx: after a restart the volume server needs a moment to rejoin the master
	local got=''
	for _ in $(seq 1 60); do
		got="$(s3 "http://seaweedfs:8333/$bucket/$1")"
		case "$got" in *5??) sleep 1 ;; *) break ;; esac
	done
	printf '%s' "$got"
}
storage_running() { "$dc" ps --status running --services | grep -qx seaweedfs && echo yes || echo no; }
wait_for_storage() {
	for _ in $(seq 1 60); do
		code="$(s3 -X PUT "http://seaweedfs:8333/$bucket" 2>/dev/null || true)"
		case "$code" in *200 | *409) return 0 ;; esac
		sleep 1
	done
	echo "SeaweedFS did not answer" >&2
	return 1
}

echo "Starting the stack"
"$dc" up -d --wait >/dev/null
wait_for_storage
sql "CREATE TABLE evidence_row (id INT PRIMARY KEY, note VARCHAR(32)); INSERT INTO evidence_row VALUES (1, 'before');"
put evidence.txt before

backups="$work/backup"
mkdir -p "$backups"
touch -t 200001010000 "$backups/hayi-2000-01-01T0000Z.sql.gz" "$backups/hayi-objects-2000-01-01T0000Z.tar.gz" \
	"$backups/notes.txt"

echo "1. One backup run: database and files, one timestamp, SeaweedFS running again"
HAYI_BACKUP_DIR="$backups" "$here/../backup.sh" >/dev/null
dump="$(find "$backups" -name 'hayi-2*.sql.gz' ! -name 'hayi-2000-*' | head -1)"
stamp="$(basename "$dump" .sql.gz)"
stamp="${stamp#hayi-}"
check "dump written" yes "$([ -n "$dump" ] && echo yes || echo no)"
check "objects written with the same stamp" yes \
	"$([ -f "$backups/hayi-objects-$stamp.tar.gz" ] && echo yes || echo no)"
check "SeaweedFS running after the backup" yes "$(storage_running)"
wait_for_storage
check "object readable after the backup" before200 "$(object evidence.txt)"
check "old dump rotated away" no "$([ -e "$backups/hayi-2000-01-01T0000Z.sql.gz" ] && echo yes || echo no)"
check "old objects rotated away" no "$([ -e "$backups/hayi-objects-2000-01-01T0000Z.tar.gz" ] && echo yes || echo no)"
check "other files kept" yes "$([ -e "$backups/notes.txt" ] && echo yes || echo no)"
check "no partial file left" 0 "$(find "$backups" -name '*.partial' | wc -l | tr -d ' ')"

echo "2. Restore brings back the database and the files of that run"
sql "UPDATE evidence_row SET note = 'after' WHERE id = 1;"
s3 -X DELETE "http://seaweedfs:8333/$bucket/evidence.txt" >/dev/null
put late.txt late
printf 'RESTORE\n' | "$here/../restore.sh" "$dump" >/dev/null
wait_for_storage
check "row as backed up" before "$(sql 'SELECT note FROM evidence_row WHERE id = 1;')"
check "deleted object back" before200 "$(object evidence.txt)"
check "object added later gone" 404 "$(object late.txt | tail -c 3)"

echo "3. A database-only restore leaves the files alone"
put later.txt later
printf 'RESTORE\n' | "$here/../restore.sh" "$dump" none >/dev/null
wait_for_storage
check "file kept" later200 "$(object later.txt)"

echo "4. Cancelled restore changes nothing"
sql "UPDATE evidence_row SET note = 'kept' WHERE id = 1;"
printf 'no\n' | "$here/../restore.sh" "$dump" >/dev/null 2>&1 || true
check "row unchanged" kept "$(sql 'SELECT note FROM evidence_row WHERE id = 1;')"

echo "4b. A broken objects archive (a .gz that is not a tar) is refused before anything changes"
sql "UPDATE evidence_row SET note = 'untouched' WHERE id = 1;"
put untouched.txt untouched
printf 'not a tar\n' | gzip > "$work/broken.tar.gz"
if printf 'RESTORE\n' | "$here/../restore.sh" "$dump" "$work/broken.tar.gz" >/dev/null 2>&1; then
	fail "restore should refuse the archive"
else
	pass "restore refused the archive"
fi
: | gzip > "$work/empty.tar.gz"
if printf 'RESTORE\n' | "$here/../restore.sh" "$dump" "$work/empty.tar.gz" >/dev/null 2>&1; then
	fail "restore should refuse an empty .gz"
else
	pass "restore refused an empty .gz"
fi
mkdir -p "$work/not-seaweedfs" && echo x > "$work/not-seaweedfs/file.txt"
tar -czf "$work/other.tar.gz" -C "$work/not-seaweedfs" .
if printf 'RESTORE\n' | "$here/../restore.sh" "$dump" "$work/other.tar.gz" >/dev/null 2>&1; then
	fail "restore should refuse a tar that is not SeaweedFS data"
else
	pass "restore refused a tar that is not SeaweedFS data"
fi
check "row unchanged" untouched "$(sql 'SELECT note FROM evidence_row WHERE id = 1;')"
check "files unchanged" untouched200 "$(object untouched.txt)"

echo "5. Database only (as deploy.sh asks): no objects file, SeaweedFS never stopped"
only="$work/db-only"
HAYI_BACKUP_DIR="$only" HAYI_BACKUP_OBJECTS=0 "$here/../backup.sh" >/dev/null
check "dump written" 1 "$(find "$only" -name 'hayi-*.sql.gz' | wc -l | tr -d ' ')"
check "no objects file" 0 "$(find "$only" -name 'hayi-objects-*' | wc -l | tr -d ' ')"

echo "6. A failed file copy: the run fails, no partial file, SeaweedFS started again"
failed="$work/failed"
if HAYI_BACKUP_DIR="$failed" HAYI_TEST_FAIL_RUN=1 "$here/../backup.sh" >/dev/null 2>&1; then
	fail "backup should fail"
else
	pass "backup failed"
fi
check "no objects file" 0 "$(find "$failed" -name 'hayi-objects-*' | wc -l | tr -d ' ')"
check "SeaweedFS running" yes "$(storage_running)"

echo "7. SeaweedFS started during the copy (a deploy): the run fails and keeps no objects file"
raced="$work/raced"
if HAYI_BACKUP_DIR="$raced" HAYI_TEST_START_DURING_RUN=1 "$here/../backup.sh" >/dev/null 2>&1; then
	fail "backup should fail"
else
	pass "backup failed"
fi
check "no objects file" 0 "$(find "$raced" -name 'hayi-objects-*' | wc -l | tr -d ' ')"
check "SeaweedFS running" yes "$(storage_running)"

if [ "$failures" -gt 0 ]; then
	echo "$failures check(s) failed" >&2
	exit 1
fi
echo "All backup checks passed"
