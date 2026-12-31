#!/usr/bin/env bash
# shellcheck disable=SC2016 # the single-quoted $VARS expand inside the containers, on purpose
# Nightly backup of the server stack, keeping the last 7 days (BE #196, BE #221). Run from cron (deploy/RUNBOOK.md):
#   0 3 * * * /home/ubuntu/hayi-shop-backend/deploy/backup.sh >> /home/ubuntu/backup/backup.log 2>&1
# Writes, with one shared timestamp:
#   hayi-<stamp>.sql.gz          MySQL dump (consistent InnoDB snapshot, the shop keeps running)
#   hayi-objects-<stamp>.tar.gz  the SeaweedFS data (uploaded files: payment and refund evidence, product images)
# The database goes first: objects copied a moment later can only be newer (an unused file after a restore), never
# missing for a row of the dump. SeaweedFS is stopped while its data is copied, so the copy is consistent; uploads
# fail for those seconds and the shop otherwise keeps running. It is started again whatever happens.
# HAYI_BACKUP_DIR (default ~/backup), HAYI_BACKUP_KEEP_DAYS (default 7) and HAYI_BACKUP_OBJECTS (default 1; 0 = the
# database only, as deploy/deploy.sh does before a deploy) override the defaults; HAYI_DEPLOY_DC points at another
# compose wrapper (tests). Every file is written to a temporary name first, so a failed run never replaces or rotates
# away a good backup.
set -euo pipefail
here="$(cd "$(dirname "$0")" && pwd)"
dc="${HAYI_DEPLOY_DC:-$here/dc.sh}"
dir="${HAYI_BACKUP_DIR:-$HOME/backup}"
keep_days="${HAYI_BACKUP_KEEP_DAYS:-7}"
objects="${HAYI_BACKUP_OBJECTS:-1}"
mkdir -p "$dir"
chmod 700 "$dir"
umask 077

stamp="$(date -u +%Y-%m-%dT%H%MZ)"
target="$dir/hayi-$stamp.sql.gz"
tmp="$target.partial"
objects_target="$dir/hayi-objects-$stamp.tar.gz"
objects_tmp="$objects_target.partial"
storage_stopped=0
finish() {
	rm -f "$tmp" "$objects_tmp"
	if [ "$storage_stopped" = 1 ]; then
		"$dc" start seaweedfs >/dev/null || echo "$(date -u +%FT%TZ) SeaweedFS did not start again: run deploy/dc.sh up -d" >&2
	fi
}
trap finish EXIT

# --single-transaction: a consistent InnoDB snapshot without locking the shop. Routines/triggers/events: none
# today, included so a restore stays complete if they appear.
"$dc" exec -T mysql sh -c \
	'MYSQL_PWD="$MYSQL_ROOT_PASSWORD" exec mysqldump -uroot --single-transaction --routines --triggers --events \
		--set-gtid-purged=OFF --databases "$MYSQL_DATABASE"' | gzip -9 > "$tmp"
gzip -t "$tmp"
mv "$tmp" "$target"
echo "$(date -u +%FT%TZ) backup written: $target ($(du -h "$target" | cut -f1))"

if [ "$objects" = 1 ]; then
	# Set before the stop: a TERM while it runs must still start SeaweedFS again.
	storage_stopped=1
	"$dc" stop seaweedfs >/dev/null
	# A one-off container of the same service mounts the same volume while the server is stopped.
	"$dc" run --rm -T --no-deps --entrypoint tar seaweedfs -czf - -C /data . > "$objects_tmp"
	# Something else (a deploy's `up -d`) may have started it during the copy: then the copy may be inconsistent.
	if "$dc" ps --status running --services | grep -qx seaweedfs; then
		storage_stopped=0
		echo "$(date -u +%FT%TZ) SeaweedFS was started during the copy (a deploy?): objects copy discarded" >&2
		exit 1
	fi
	"$dc" start seaweedfs >/dev/null
	storage_stopped=0
	gzip -t "$objects_tmp"
	mv "$objects_tmp" "$objects_target"
	echo "$(date -u +%FT%TZ) objects written: $objects_target ($(du -h "$objects_target" | cut -f1))"
fi

# Rotation: only our own files, only after a good run.
find "$dir" -maxdepth 1 \( -name 'hayi-*.sql.gz' -o -name 'hayi-objects-*.tar.gz' \) -type f \
	-mtime +"$((keep_days - 1))" -print -delete
