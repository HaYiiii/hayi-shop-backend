#!/usr/bin/env bash
# Deploys a pair of image tags on this server, smoke-checks the stack, and rolls back to the pair that was running
# if anything fails (BE #197, deploy/RUNBOOK.md §7). The deploy-staging workflow runs it over SSH; it works by hand too.
#
#   deploy/deploy.sh [--backend <sha>] [--frontend <sha>]
#
# A tag you leave out keeps the value in deploy/.env. Exit codes:
#   0  deployed, smoke check passed
#   1  failed and rolled back: the previous tags are in deploy/.env again and passed the smoke check
#   2  failed and the rollback failed too: someone has to look now (deploy/dc.sh ps, deploy/dc.sh logs backend)
#
# Smoke check, from inside the compose network: backend readiness, then customer-web and backoffice-web return 2xx.
# The rollback does not undo migrations: Flyway never goes back (RUNBOOK §4).
#
# Before `up` it takes a MySQL dump with deploy/backup.sh (HAYI_DEPLOY_BACKUP=0 skips it; the stack must be running,
# so the very first start is still RUNBOOK §1 by hand).
#
# Tests (deploy/test/rollback-test.sh) set HAYI_DEPLOY_DC and HAYI_DEPLOY_ENV_FILE to a stand-in stack.
set -euo pipefail

here="$(cd "$(dirname "$0")" && pwd)"
dc="${HAYI_DEPLOY_DC:-$here/dc.sh}"
env_file="${HAYI_DEPLOY_ENV_FILE:-$here/.env}"
wait_timeout="${HAYI_DEPLOY_WAIT_TIMEOUT:-600}"
smoke_retries="${HAYI_DEPLOY_SMOKE_RETRIES:-30}"
curl_image='curlimages/curl:8.17.0@sha256:935d9100e9ba842cdb060de42472c7ca90cfe9a7c96e4dacb55e79e560b3ff40'

usage="usage: deploy/deploy.sh [--backend <sha>] [--frontend <sha>]"
backend_tag=''
frontend_tag=''
while [ $# -gt 0 ]; do
	case "$1" in
		--backend) backend_tag="${2:?$usage}"; shift 2 ;;
		--frontend) frontend_tag="${2:?$usage}"; shift 2 ;;
		*) echo "$usage" >&2; exit 64 ;;
	esac
done

log() { printf '[deploy %s] %s\n' "$(date -u +%H:%M:%S)" "$*"; }

[ -f "$env_file" ] || { echo "$env_file not found (deploy/RUNBOOK.md §1)" >&2; exit 64; }

tag_of() {
	grep -E "^$1=" "$env_file" | tail -n 1 | cut -d= -f2- | tr -d "'\""
}

# Rewrites one KEY=value line in place; `cat >` keeps the file's owner and mode (0600).
set_tag() {
	local key="$1" value="$2" tmp
	tmp="$(mktemp)"
	if grep -qE "^$key=" "$env_file"; then
		sed -E "s|^$key=.*|$key=$value|" "$env_file" > "$tmp"
	else
		cat "$env_file" > "$tmp"
		printf '%s=%s\n' "$key" "$value" >> "$tmp"
	fi
	cat "$tmp" > "$env_file"
	rm -f "$tmp"
}

is_sha() { [[ "$1" =~ ^[0-9a-f]{40}$ ]]; }

old_backend="$(tag_of HAYI_BACKEND_TAG)"
old_frontend="$(tag_of HAYI_FRONTEND_TAG)"
new_backend="${backend_tag:-$old_backend}"
new_frontend="${frontend_tag:-$old_frontend}"
for tag in "$new_backend" "$new_frontend"; do
	is_sha "$tag" || { echo "image tag '$tag' is not a full commit sha" >&2; exit 64; }
done

use_tags() {
	set_tag HAYI_BACKEND_TAG "$1"
	set_tag HAYI_FRONTEND_TAG "$2"
}

smoke() {
	local cid url
	cid="$("$dc" ps -q backend)"
	[ -n "$cid" ] || { log "smoke: no backend container"; return 1; }
	# The curl container joins the backend's network namespace: 127.0.0.1 is the backend, service names resolve.
	for url in http://127.0.0.1:8080/actuator/health/readiness http://customer-web:3000/ http://backoffice-web:8080/; do
		if docker run --rm --network "container:$cid" "$curl_image" -fsSL -o /dev/null --max-time 10 \
			--retry "$smoke_retries" --retry-delay 2 --retry-all-errors "$url"; then
			log "smoke: $url OK"
		else
			log "smoke: $url FAILED"
			return 1
		fi
	done
}

up() {
	"$dc" up -d --wait --wait-timeout "$wait_timeout" && smoke
}

log "backend  $old_backend -> $new_backend"
log "frontend $old_frontend -> $new_frontend"

use_tags "$new_backend" "$new_frontend"
# Pull first: a tag with no image (CI not green yet, wrong sha) fails here, before anything is restarted.
if ! "$dc" pull backend customer-web backoffice-web; then
	use_tags "$old_backend" "$old_frontend"
	log "pull failed: nothing was changed, deploy/.env keeps the previous tags"
	exit 1
fi

# A dump before the new backend can run migrations: the only way back past one (RUNBOOK §4, §5).
if [ "${HAYI_DEPLOY_BACKUP:-1}" = 1 ] && ! "$here/backup.sh"; then
	use_tags "$old_backend" "$old_frontend"
	log "backup failed: nothing was changed, deploy/.env keeps the previous tags"
	exit 1
fi

if up; then
	log "deployed: backend $new_backend, frontend $new_frontend"
	exit 0
fi

log "new version failed; rolling back to backend $old_backend, frontend $old_frontend"
"$dc" logs --tail 80 backend || true
use_tags "$old_backend" "$old_frontend"
if up; then
	log "rolled back: the previous version is running again and passed the smoke check"
	exit 1
fi
log "ROLLBACK FAILED: the stack is not healthy. Check: deploy/dc.sh ps; deploy/dc.sh logs backend"
exit 2
