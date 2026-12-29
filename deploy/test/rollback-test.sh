#!/usr/bin/env bash
# Tests deploy/deploy.sh on a stand-in compose stack (BE #197): good deploys, a broken version rolled back, a run
# killed halfway, a tag with no image, bad input, a failed backup, a busy lock, old images pruned and a failed
# rollback. Needs only Docker; runs in CI (job "Deploy scripts") and locally:
#
#   deploy/test/rollback-test.sh
#
# Images come from a throwaway registry on localhost:$HAYI_TEST_REGISTRY_PORT (default 5555, not 5000: macOS uses it).
set -euo pipefail

here="$(cd "$(dirname "$0")" && pwd)"
port="${HAYI_TEST_REGISTRY_PORT:-5555}"
export HAYI_TEST_REGISTRY_PORT="$port"
registry_image='registry:3@sha256:b16f50434f3fc0f545c4b340b166b0d80f229c027859729bff1407396d006586'
repo="localhost:$port/hayi-deploy-test/app"
work="$(mktemp -d)"
registry="hayi-deploy-test-registry"

good_a=aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa
good_b=bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb
good_e=eeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeee
good_f=ffffffffffffffffffffffffffffffffffffffff
broken=cccccccccccccccccccccccccccccccccccccccc
missing=dddddddddddddddddddddddddddddddddddddddd

cat > "$work/dc.sh" <<EOF
#!/usr/bin/env bash
exec docker compose -f "$here/compose.yaml" --env-file "$work/.env" "\$@"
EOF
chmod +x "$work/dc.sh"

sleeper=''
cleanup() {
	[ -n "$sleeper" ] && kill "$sleeper" 2>/dev/null || true
	"$work/dc.sh" down --remove-orphans >/dev/null 2>&1 || true
	docker rm -f "$registry" >/dev/null 2>&1 || true
	for ref in $(docker image ls "$repo" --format '{{.Repository}}:{{.Tag}}' 2>/dev/null); do
		docker image rm "$ref" >/dev/null 2>&1 || true
	done
	rm -rf "$work"
}
trap cleanup EXIT

fail() { echo "FAIL: $*" >&2; exit 1; }

docker rm -f "$registry" >/dev/null 2>&1 || true
docker run -d --name "$registry" -p "127.0.0.1:$port:5000" "$registry_image" >/dev/null
for _ in $(seq 1 30); do
	curl -fsS "http://127.0.0.1:$port/v2/" >/dev/null 2>&1 && break
	sleep 1
done

docker build -q -t "$repo:$good_a" --build-arg READY=1 "$here" >/dev/null
for tag in "$good_b" "$good_e" "$good_f"; do
	docker tag "$repo:$good_a" "$repo:$tag"
done
docker build -q -t "$repo:$broken" --build-arg READY=0 "$here" >/dev/null
for tag in "$good_a" "$good_b" "$good_e" "$good_f" "$broken"; do
	docker push -q "$repo:$tag" >/dev/null
	docker rmi "$repo:$tag" >/dev/null # pulled again by deploy.sh, as on the server
done

printf 'HAYI_BACKEND_TAG=%s\nHAYI_FRONTEND_TAG=%s\nOTHER=kept\n' "$good_a" "$good_a" > "$work/.env"
chmod 600 "$work/.env"

export HAYI_DEPLOY_DC="$work/dc.sh" HAYI_DEPLOY_ENV_FILE="$work/.env" HAYI_DEPLOY_STATE_DIR="$work"
export HAYI_DEPLOY_WAIT_TIMEOUT=60 HAYI_DEPLOY_SMOKE_RETRIES=3 HAYI_DEPLOY_BACKUP=0 # no MySQL in the stand-in

deploy() {
	local code=0
	"$here/../deploy.sh" "$@" >&2 || code=$?
	echo "$code"
}
expect() { # expect <code> <what> -- deploy arguments
	local code="$1" what="$2"
	shift 3
	[ "$(deploy "$@" | tail -n 1)" = "$code" ] || fail "$what: did not exit $code"
}
tag_in() { grep -E "^$1=" "$2" | cut -d= -f2; }
tag_in_env() { tag_in "$1" "$work/.env"; }
running() {
	docker inspect --format '{{.Config.Image}}' "$("$work/dc.sh" ps -q "$1")" | sed 's/.*://'
}
has_image() { docker image inspect "$repo:$1" >/dev/null 2>&1; }

echo "== 1. first deploy of a good version"
expect 0 "good deploy" -- --backend "$good_a" --frontend "$good_a"
[ "$(running backend)" = "$good_a" ] || fail "backend not on $good_a"
[ "$(tag_in HAYI_BACKEND_TAG "$work/.deploy-last-good")" = "$good_a" ] || fail "last good not recorded"

echo "== 2. upgrade the backend only"
expect 0 "upgrade" -- --backend "$good_b"
[ "$(tag_in_env HAYI_BACKEND_TAG)" = "$good_b" ] || fail ".env backend tag not $good_b"
[ "$(tag_in_env HAYI_FRONTEND_TAG)" = "$good_a" ] || fail "frontend tag changed"
[ "$(running backend)" = "$good_b" ] || fail "backend not on $good_b"

echo "== 3. a broken backend is rolled back; its log stays in a file, not in the output"
code=0
"$here/../deploy.sh" --backend "$broken" >"$work/broken.out" 2>&1 || code=$?
cat "$work/broken.out" >&2
[ "$code" = 1 ] || fail "broken deploy exited $code, not 1"
[ "$(tag_in_env HAYI_BACKEND_TAG)" = "$good_b" ] || fail ".env not back on $good_b"
[ "$(running backend)" = "$good_b" ] || fail "backend not running $good_b after the rollback"
grep -q 'kept on the server' "$work/broken.out" || fail "no path of the failed backend log printed"
saved=("$work"/.deploy-failed-backend-*.log)
[ -f "${saved[0]}" ] || fail "failed backend log not saved"
[ "$(stat -c %a "${saved[0]}" 2>/dev/null || stat -f %Lp "${saved[0]}")" = 600 ] || fail "failed backend log not mode 600"
grep -q 'stand-in-secret-log-line' "${saved[0]}" || fail "failed backend log does not hold the backend's output"
grep -q 'stand-in-secret-log-line' "$work/broken.out" && fail "backend log lines printed to the output"

echo "== 4. a tag with no image changes nothing"
before="$("$work/dc.sh" ps -q backend)"
expect 1 "missing image" -- --backend "$missing"
[ "$(tag_in_env HAYI_BACKEND_TAG)" = "$good_b" ] || fail ".env changed after a failed pull"
[ "$("$work/dc.sh" ps -q backend)" = "$before" ] || fail "backend was restarted after a failed pull"

echo "== 5. bad input changes nothing"
expect 64 "non-sha tag" -- --backend main
grep -v '^HAYI_FRONTEND_TAG=' "$work/.env" > "$work/no-tag.env"
code=0
HAYI_DEPLOY_ENV_FILE="$work/no-tag.env" "$here/../deploy.sh" --backend "$good_b" >/dev/null 2>"$work/err" || code=$?
[ "$code" = 64 ] || fail ".env without a tag line exited $code, not 64"
grep -q 'has no HAYI_FRONTEND_TAG line' "$work/err" || fail "no message for a missing tag line"

echo "== 6. a failed backup changes nothing"
code=0
HAYI_DEPLOY_BACKUP=1 HAYI_DEPLOY_BACKUP_CMD=false "$here/../deploy.sh" --backend "$good_e" >&2 || code=$?
[ "$code" = 1 ] || fail "failed backup exited $code, not 1"
[ "$(tag_in_env HAYI_BACKEND_TAG)" = "$good_b" ] || fail ".env changed after a failed backup"
[ "$(running backend)" = "$good_b" ] || fail "backend restarted after a failed backup"

echo "== 7. old images are pruned, the running and the previous good pair kept"
expect 0 "deploy e" -- --backend "$good_e" --frontend "$good_e"
expect 0 "deploy f" -- --backend "$good_f" --frontend "$good_f"
has_image "$good_f" || fail "running image pruned"
has_image "$good_e" || fail "previous good image pruned"
! has_image "$good_a" || fail "$good_a not pruned"
! has_image "$good_b" || fail "$good_b not pruned"

# Starts a deploy of the broken backend and kills it while `up --wait` waits for that backend: .env already holds
# the new tag, no rollback has started.
deploy_broken_and_kill() {
	"$here/../deploy.sh" --backend "$broken" >"$work/killed.log" 2>&1 &
	local victim=$!
	for _ in $(seq 1 120); do
		[ "$(tag_in_env HAYI_BACKEND_TAG)" = "$broken" ] && grep -q 'Waiting' "$work/killed.log" && break
		sleep 0.5
	done
	kill -9 "$victim" 2>/dev/null || true
	wait "$victim" 2>/dev/null || true
	sleep 3 # its curl / compose children may still be finishing
	rm -rf "$work/.deploy-lock" # a lock whose pid is gone is taken over anyway; keep the test independent of pid reuse
	[ "$(tag_in_env HAYI_BACKEND_TAG)" = "$broken" ] || fail "test setup: .env should hold the broken tag after the kill"
}

echo "== 8. a run killed halfway: the next rollback still goes to the last good pair"
deploy_broken_and_kill
expect 1 "deploy after a killed run" -- --backend "$broken"
[ "$(tag_in_env HAYI_BACKEND_TAG)" = "$good_f" ] || fail ".env not back on the last good $good_f"
[ "$(running backend)" = "$good_f" ] || fail "backend not on the last good $good_f"

echo "== 8b. the very first automatic deploy killed halfway: rollback goes to what .env ran before it"
rm -f "$work/.deploy-last-good"
deploy_broken_and_kill
expect 1 "deploy after a killed first run" -- --backend "$broken"
[ "$(tag_in_env HAYI_BACKEND_TAG)" = "$good_f" ] || fail ".env not back on $good_f after a killed first run"
[ "$(running backend)" = "$good_f" ] || fail "backend not on $good_f after a killed first run"

echo "== 9. a busy lock changes nothing"
sleep 60 &
sleeper=$!
mkdir "$work/.deploy-lock"
echo "$sleeper" > "$work/.deploy-lock/pid"
expect 75 "busy lock" -- --backend "$good_e"
[ "$(tag_in_env HAYI_BACKEND_TAG)" = "$good_f" ] || fail ".env changed while locked"
kill "$sleeper"
sleeper=''
rm -rf "$work/.deploy-lock"

echo "== 10. the rollback fails too: exit 2"
printf 'HAYI_BACKEND_TAG=%s\nHAYI_FRONTEND_TAG=%s\n' "$missing" "$missing" > "$work/.deploy-last-good"
expect 2 "failed rollback" -- --backend "$broken"

[ "$(tag_in_env OTHER)" = kept ] || fail "other .env lines changed"
[ "$(stat -c %a "$work/.env" 2>/dev/null || stat -f %Lp "$work/.env")" = 600 ] || fail ".env mode changed"
ls "$work"/.env.* >/dev/null 2>&1 && fail "temporary .env copies left behind"
echo "PASS: deploy.sh deploys, rolls back (also after a killed run), refuses bad input and prunes old images"
