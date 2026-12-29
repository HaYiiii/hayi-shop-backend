#!/usr/bin/env bash
# Starts deploy/deploy.sh in its own session, so a dropped SSH connection or a cancelled workflow job does not kill
# it halfway (BE #197). Prints one line, `<pid> <log file> <status file>`; the status file gets deploy.sh's exit
# code when it ends. The deploy-staging workflow follows the log with `tail --pid` and then reads the status.
#
#   deploy/deploy-detached.sh [--backend <sha>] [--frontend <sha>]
#
# Logs go to HAYI_DEPLOY_LOG_DIR (default ~/deploy-logs); runs older than 30 days are removed.
set -euo pipefail

here="$(cd "$(dirname "$0")" && pwd)"
dir="${HAYI_DEPLOY_LOG_DIR:-$HOME/deploy-logs}"
mkdir -p "$dir"
chmod 700 "$dir"
find "$dir" -maxdepth 1 -name 'deploy-*' -type f -mtime +30 -delete

stamp="$(date -u +%Y%m%dT%H%M%SZ)"
export HAYI_DETACHED_LOG="$dir/deploy-$stamp-$$.log"
export HAYI_DETACHED_STATUS="$HAYI_DETACHED_LOG.status"

# shellcheck disable=SC2016 # expanded by the inner shell
run=(bash -c '"$0" "$@" > "$HAYI_DETACHED_LOG" 2>&1 < /dev/null; echo "$?" > "$HAYI_DETACHED_STATUS"' "$here/deploy.sh" "$@")
if command -v setsid > /dev/null; then
	setsid nohup "${run[@]}" > /dev/null 2>&1 < /dev/null &
else
	nohup "${run[@]}" > /dev/null 2>&1 < /dev/null &
fi
echo "$! $HAYI_DETACHED_LOG $HAYI_DETACHED_STATUS"
