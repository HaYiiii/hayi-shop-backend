#!/usr/bin/env bash
# Deploys a pair of image tags on this server, smoke-checks the stack, and rolls back to the last pair that passed
# a smoke check if anything fails (BE #197, deploy/RUNBOOK.md §7). The deploy-staging workflow starts it with
# deploy/deploy-detached.sh, so it outlives the SSH session; it works by hand too.
#
#   deploy/deploy.sh [--backend <sha>] [--frontend <sha>]
#
# A tag you leave out keeps the value in deploy/.env. Exit codes:
#   0   deployed, smoke check passed
#   1   failed and rolled back: the last good tags are in deploy/.env again and passed the smoke check
#   2   failed and the rollback failed too: someone has to look now (deploy/dc.sh ps, deploy/dc.sh logs backend)
#   64  bad arguments or deploy/.env without a tag line: nothing was changed
#   75  another deploy is running: nothing was changed
#
# Order: tags -> pull (a missing image stops here) -> MySQL dump (deploy/backup.sh; HAYI_DEPLOY_BACKUP=0 skips it)
# -> up --wait -> smoke check from inside the compose network (backend readiness, both webs 2xx). After a passed
# smoke check the pair is recorded in deploy/.deploy-last-good; that file, never deploy/.env, is the rollback
# target, so a run killed halfway (lost SSH, timeout) cannot make a broken pair the next rollback target. Then old
# images are removed, keeping the current and the previous good pair. The rollback does not undo migrations:
# Flyway never goes back (RUNBOOK §4). The very first start of a stack is still RUNBOOK §1 by hand.
#
# Tests (deploy/test/rollback-test.sh) point HAYI_DEPLOY_DC, HAYI_DEPLOY_ENV_FILE, HAYI_DEPLOY_STATE_DIR and
# HAYI_DEPLOY_BACKUP_CMD at a stand-in stack.
set -euo pipefail

here="$(cd "$(dirname "$0")" && pwd)"
dc="${HAYI_DEPLOY_DC:-$here/dc.sh}"
env_file="${HAYI_DEPLOY_ENV_FILE:-$here/.env}"
state_dir="${HAYI_DEPLOY_STATE_DIR:-$here}"
backup_cmd="${HAYI_DEPLOY_BACKUP_CMD:-$here/backup.sh}"
wait_timeout="${HAYI_DEPLOY_WAIT_TIMEOUT:-600}"
smoke_retries="${HAYI_DEPLOY_SMOKE_RETRIES:-30}"
curl_image='curlimages/curl:8.17.0@sha256:935d9100e9ba842cdb060de42472c7ca90cfe9a7c96e4dacb55e79e560b3ff40'
last_good="$state_dir/.deploy-last-good"
lock="$state_dir/.deploy-lock"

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
die() { local code="$1"; shift; log "$*" >&2; exit "$code"; }

[ -f "$env_file" ] || die 64 "$env_file not found (deploy/RUNBOOK.md §1)"

# One deploy at a time on this server. A lock left by a killed run (its pid is gone) is taken over.
if ! mkdir "$lock" 2>/dev/null; then
	holder="$(cat "$lock/pid" 2>/dev/null || true)"
	if [ -n "$holder" ] && kill -0 "$holder" 2>/dev/null; then
		die 75 "another deploy (pid $holder) is running: nothing was changed"
	fi
	log "taking over the lock of a deploy that is gone (pid ${holder:-unknown})"
	rm -rf "$lock"
	mkdir "$lock"
fi
echo "$$" > "$lock/pid"
trap 'rm -rf "$lock"' EXIT

tag_of() {
	local line
	line="$(grep -E "^$1=" "$2" | tail -n 1)" || return 1
	printf '%s' "${line#*=}" | tr -d "'\""
}

is_sha() { [[ "$1" =~ ^[0-9a-f]{40}$ ]]; }

# Replaces deploy/.env atomically: a temporary file beside it (mode 0600, git-ignored), then rename. It holds the
# signing and MFA keys, so it is never truncated in place.
use_tags() {
	local tmp
	tmp="$(umask 077 && mktemp "$env_file.XXXXXX")"
	awk -v b="$1" -v f="$2" '
		/^HAYI_BACKEND_TAG=/ { print "HAYI_BACKEND_TAG=" b; next }
		/^HAYI_FRONTEND_TAG=/ { print "HAYI_FRONTEND_TAG=" f; next }
		{ print }' "$env_file" > "$tmp"
	chmod 600 "$tmp"
	mv -f "$tmp" "$env_file"
}

record_good() {
	local tmp
	tmp="$(mktemp "$last_good.XXXXXX")"
	printf 'HAYI_BACKEND_TAG=%s\nHAYI_FRONTEND_TAG=%s\n' "$1" "$2" > "$tmp"
	mv -f "$tmp" "$last_good"
}

for key in HAYI_BACKEND_TAG HAYI_FRONTEND_TAG; do
	grep -qE "^$key=" "$env_file" || die 64 "$env_file has no $key line: add one (deploy/RUNBOOK.md §2); nothing was changed"
done
env_backend="$(tag_of HAYI_BACKEND_TAG "$env_file")"
env_frontend="$(tag_of HAYI_FRONTEND_TAG "$env_file")"
# The rollback target: the last pair that passed a smoke check; before the first automatic deploy, what .env runs.
if [ -f "$last_good" ]; then
	good_backend="$(tag_of HAYI_BACKEND_TAG "$last_good")"
	good_frontend="$(tag_of HAYI_FRONTEND_TAG "$last_good")"
else
	good_backend="$env_backend"
	good_frontend="$env_frontend"
fi
new_backend="${backend_tag:-$env_backend}"
new_frontend="${frontend_tag:-$env_frontend}"
for tag in "$new_backend" "$new_frontend"; do
	is_sha "$tag" || die 64 "image tag '$tag' is not a full commit sha; nothing was changed"
done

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

# deploy/Caddyfile is bind-mounted as a single file. `git merge` replaces the file (a new inode), and the running
# container keeps seeing the old one, so `caddy reload` would read the old config. Only recreating the container
# mounts the new file; that drops open connections for a moment, so it happens only when the file's checksum
# differs from the one recorded at the last recreate.
refresh_caddy() {
	local caddyfile="$here/Caddyfile" seen="$state_dir/.deploy-caddyfile.cksum" now
	[ -f "$caddyfile" ] && [ -n "$("$dc" ps -q caddy 2>/dev/null || true)" ] || return 0
	now="$(cksum < "$caddyfile")"
	[ -f "$seen" ] && [ "$(cat "$seen")" = "$now" ] && return 0
	if "$dc" up -d --no-deps --force-recreate caddy; then
		printf '%s\n' "$now" > "$seen"
		log "caddy recreated with the current Caddyfile"
	else
		log "caddy recreate failed: run deploy/dc.sh up -d --force-recreate caddy"
	fi
}

# Removes images of our repositories that are neither the running pair nor the previous good one.
prune() {
	local keep="$1 $2 $3 $4" image repo ref tag
	for image in $("$dc" config --images 2>/dev/null | sort -u); do
		case "$image" in *@*) continue ;; esac # base images pinned by digest: not ours
		repo="${image%:*}"
		for ref in $(docker image ls "$repo" --format '{{.Repository}}:{{.Tag}}' 2>/dev/null); do
			tag="${ref##*:}"
			is_sha "$tag" || continue
			case " $keep " in *" $tag "*) continue ;; esac
			docker image rm "$ref" >/dev/null 2>&1 && log "pruned $ref" || true
		done
	done
}

log "backend  $env_backend -> $new_backend (last good $good_backend)"
log "frontend $env_frontend -> $new_frontend (last good $good_frontend)"

# No record yet (first automatic deploy): record what .env runs now before .env changes, so a run killed after this
# point still rolls back to it, never to the new tag it was writing.
[ -f "$last_good" ] || record_good "$good_backend" "$good_frontend"

use_tags "$new_backend" "$new_frontend"
# Pull first: a tag with no image (CI not green yet, wrong sha) fails here, before anything is restarted.
if ! "$dc" pull backend customer-web backoffice-web; then
	use_tags "$env_backend" "$env_frontend"
	die 1 "pull failed: nothing was changed, deploy/.env keeps the previous tags"
fi

# A dump before the new backend can run migrations: the only way back past one (RUNBOOK §4, §5). Database only:
# migrations never touch the uploaded files, and the nightly backup has them without stopping storage now (BE #221).
if [ "${HAYI_DEPLOY_BACKUP:-1}" = 1 ] && ! HAYI_BACKUP_OBJECTS=0 "$backup_cmd"; then
	use_tags "$env_backend" "$env_frontend"
	die 1 "backup failed: nothing was changed, deploy/.env keeps the previous tags"
fi

if up; then
	record_good "$new_backend" "$new_frontend"
	refresh_caddy
	prune "$new_backend" "$new_frontend" "$good_backend" "$good_frontend"
	log "deployed: backend $new_backend, frontend $new_frontend"
	exit 0
fi

log "new version failed; rolling back to the last good backend $good_backend, frontend $good_frontend"
# The backend log stays on the server: the workflow streams this output into a public Actions log, and the log can
# hold personal data (phone numbers, OTP codes from the dev OTP sender). Only its path is printed.
backend_log="$state_dir/.deploy-failed-backend-$(date -u +%Y%m%dT%H%M%SZ).log"
(umask 077 && "$dc" logs --no-color --tail 200 backend > "$backend_log" 2>&1) || true
log "backend log of the failed version kept on the server: $backend_log (not printed here)"
find "$state_dir" -maxdepth 1 -name '.deploy-failed-backend-*.log' -mtime +30 -delete 2>/dev/null || true
use_tags "$good_backend" "$good_frontend"
if up; then
	record_good "$good_backend" "$good_frontend"
	log "rolled back: the last good version is running again and passed the smoke check"
	exit 1
fi
die 2 "ROLLBACK FAILED: the stack is not healthy. Check: deploy/dc.sh ps; deploy/dc.sh logs backend"
