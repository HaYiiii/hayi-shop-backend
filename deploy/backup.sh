#!/usr/bin/env bash
# Nightly MySQL dump for the server stack, keeping the last 7 days (BE #196). Run from cron (deploy/RUNBOOK.md):
#   0 3 * * * /home/ubuntu/hayi-shop-backend/deploy/backup.sh >> /home/ubuntu/backup/backup.log 2>&1
# HAYI_BACKUP_DIR (default ~/backup) and HAYI_BACKUP_KEEP_DAYS (default 7) override the defaults.
# Writes to a temporary file first, so a failed dump never replaces or rotates away a good one.
set -euo pipefail
here="$(cd "$(dirname "$0")" && pwd)"
dir="${HAYI_BACKUP_DIR:-$HOME/backup}"
keep_days="${HAYI_BACKUP_KEEP_DAYS:-7}"
mkdir -p "$dir"
chmod 700 "$dir"
umask 077

stamp="$(date -u +%Y-%m-%dT%H%MZ)"
target="$dir/hayi-$stamp.sql.gz"
tmp="$target.partial"
trap 'rm -f "$tmp"' EXIT

# --single-transaction: a consistent InnoDB snapshot without locking the shop. Routines/triggers/events: none
# today, included so a restore stays complete if they appear.
"$here/dc.sh" exec -T mysql sh -c \
	'MYSQL_PWD="$MYSQL_ROOT_PASSWORD" exec mysqldump -uroot --single-transaction --routines --triggers --events \
		--set-gtid-purged=OFF --databases "$MYSQL_DATABASE"' | gzip -9 > "$tmp"
gzip -t "$tmp"
mv "$tmp" "$target"
echo "$(date -u +%FT%TZ) backup written: $target ($(du -h "$target" | cut -f1))"

# Rotation: only our own files, only after a good dump.
find "$dir" -maxdepth 1 -name 'hayi-*.sql.gz' -type f -mtime +"$((keep_days - 1))" -print -delete
