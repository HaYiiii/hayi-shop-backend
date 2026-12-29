#!/usr/bin/env bash
# Restores a dump made by deploy/backup.sh into the server stack's MySQL (deploy/RUNBOOK.md, "Restore a backup").
# REPLACES the current database. Stops the backend and the webs first and starts them again afterwards.
#   deploy/restore.sh ~/backup/hayi-2026-12-29T0300Z.sql.gz
set -euo pipefail
here="$(cd "$(dirname "$0")" && pwd)"
dump="${1:?usage: deploy/restore.sh <hayi-....sql.gz from deploy/backup.sh>}"
gzip -t "$dump"

read -r -p "This replaces the current database with $dump. Type RESTORE to go on: " answer
[ "$answer" = RESTORE ] || { echo "Cancelled."; exit 1; }

"$here/dc.sh" stop customer-web backoffice-web backend
# The dump carries CREATE DATABASE + USE (mysqldump --databases); drop first so no table from a newer schema stays.
"$here/dc.sh" exec -T mysql sh -c 'MYSQL_PWD="$MYSQL_ROOT_PASSWORD" exec mysql -uroot -e "DROP DATABASE IF EXISTS \`$MYSQL_DATABASE\`"'
gunzip -c "$dump" | "$here/dc.sh" exec -T mysql sh -c 'MYSQL_PWD="$MYSQL_ROOT_PASSWORD" exec mysql -uroot'
"$here/dc.sh" exec -T mysql sh -c \
	'MYSQL_PWD="$MYSQL_ROOT_PASSWORD" exec mysql -uroot -e "GRANT ALL ON \`$MYSQL_DATABASE\`.* TO \`$MYSQL_USER\`@\`%\`"'
"$here/dc.sh" up -d --wait
echo "Restored $dump."
