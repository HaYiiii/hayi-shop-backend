#!/usr/bin/env bash
# shellcheck disable=SC2016 # the single-quoted $VARS expand inside the containers, on purpose
# Restores a backup made by deploy/backup.sh into the server stack (deploy/RUNBOOK.md, "Restore a backup"): the MySQL
# dump and, with it, the uploaded files of the same run (BE #221).
#   deploy/restore.sh ~/backup/hayi-2026-12-29T0300Z.sql.gz            # + hayi-objects-2026-12-29T0300Z.tar.gz if there
#   deploy/restore.sh ~/backup/hayi-2026-12-29T0300Z.sql.gz <objects.tar.gz>
#   deploy/restore.sh ~/backup/hayi-2026-12-29T0300Z.sql.gz none       # the database only, files untouched
# REPLACES the current database (and the current files when an objects archive is restored). Stops the backend and the
# webs first and starts everything again afterwards. HAYI_DEPLOY_DC points at another compose wrapper (tests).
set -euo pipefail
here="$(cd "$(dirname "$0")" && pwd)"
dc="${HAYI_DEPLOY_DC:-$here/dc.sh}"
dump="${1:?usage: deploy/restore.sh <hayi-....sql.gz from deploy/backup.sh> [<hayi-objects-....tar.gz> | none]}"
gzip -t "$dump"

name="$(basename "$dump")"
stamp="${name#hayi-}"
stamp="${stamp%.sql.gz}"
objects="${2:-$(dirname "$dump")/hayi-objects-$stamp.tar.gz}"
if [ "$objects" = none ] || { [ -z "${2:-}" ] && [ ! -f "$objects" ]; }; then
	objects=''
fi
if [ -n "$objects" ]; then
	# A whole readable tar, checked before anything is replaced: gzip -t would accept any .gz.
	# GNU tar lists a small non-tar gzip as an empty archive and exits 0, so the listing must also hold the filer
	# metadata (filerldb2/) that every SeaweedFS data dir of `server -dir=/data` has, even a fresh one.
	not_archive() { echo "$objects is not a SeaweedFS objects archive: nothing was changed." >&2; exit 1; }
	listing="$(tar -tzf "$objects" 2>/dev/null)" || not_archive
	grep -q '^\(\./\)\{0,1\}filerldb2/' <<< "$listing" || not_archive
	what="the current database with $dump and the current files with $objects"
else
	what="the current database with $dump (files stay as they are)"
fi

read -r -p "This replaces $what. Type RESTORE to go on: " answer
[ "$answer" = RESTORE ] || { echo "Cancelled."; exit 1; }

"$dc" stop customer-web backoffice-web backend
# The dump carries CREATE DATABASE + USE (mysqldump --databases); drop first so no table from a newer schema stays.
"$dc" exec -T mysql sh -c 'MYSQL_PWD="$MYSQL_ROOT_PASSWORD" exec mysql -uroot -e "DROP DATABASE IF EXISTS \`$MYSQL_DATABASE\`"'
gunzip -c "$dump" | "$dc" exec -T mysql sh -c 'MYSQL_PWD="$MYSQL_ROOT_PASSWORD" exec mysql -uroot'
"$dc" exec -T mysql sh -c \
	'MYSQL_PWD="$MYSQL_ROOT_PASSWORD" exec mysql -uroot -e "GRANT ALL ON \`$MYSQL_DATABASE\`.* TO \`$MYSQL_USER\`@\`%\`"'

if [ -n "$objects" ]; then
	# Replace the whole data dir (volumes, filer metadata, buckets) while SeaweedFS is stopped.
	"$dc" stop seaweedfs
	"$dc" run --rm -T --no-deps --entrypoint sh seaweedfs -c \
		'find /data -mindepth 1 -maxdepth 1 -exec rm -rf {} + && tar -xzf - -C /data' < "$objects"
fi
"$dc" up -d --wait
echo "Restored $dump${objects:+ and $objects}."
