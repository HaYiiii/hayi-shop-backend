#!/usr/bin/env bash
# Tests deploy/deploy.sh on a stand-in compose stack (BE #197): a good deploy, a broken version rolled back, a tag
# with no image refused before anything restarts. Needs only Docker; runs in CI (job "Deploy scripts") and locally:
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
broken=cccccccccccccccccccccccccccccccccccccccc
missing=dddddddddddddddddddddddddddddddddddddddd

cat > "$work/dc.sh" <<EOF
#!/usr/bin/env bash
exec docker compose -f "$here/compose.yaml" --env-file "$work/.env" "\$@"
EOF
chmod +x "$work/dc.sh"

cleanup() {
	"$work/dc.sh" down --remove-orphans >/dev/null 2>&1 || true
	docker rm -f "$registry" >/dev/null 2>&1 || true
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
docker tag "$repo:$good_a" "$repo:$good_b"
docker build -q -t "$repo:$broken" --build-arg READY=0 "$here" >/dev/null
for tag in "$good_a" "$good_b" "$broken"; do
	docker push -q "$repo:$tag" >/dev/null
	docker rmi "$repo:$tag" >/dev/null # pulled again by deploy.sh, as on the server
done

printf 'HAYI_BACKEND_TAG=%s\nHAYI_FRONTEND_TAG=%s\nOTHER=kept\n' "$good_a" "$good_a" > "$work/.env"
chmod 600 "$work/.env"

export HAYI_DEPLOY_DC="$work/dc.sh" HAYI_DEPLOY_ENV_FILE="$work/.env"
export HAYI_DEPLOY_WAIT_TIMEOUT=60 HAYI_DEPLOY_SMOKE_RETRIES=3 HAYI_DEPLOY_BACKUP=0 # no MySQL in the stand-in

deploy() {
	local code=0
	"$here/../deploy.sh" "$@" >&2 || code=$?
	echo "$code"
}
tag_in_env() { grep -E "^$1=" "$work/.env" | cut -d= -f2; }
running_backend() {
	docker inspect --format '{{.Config.Image}}' "$("$work/dc.sh" ps -q backend)" | sed 's/.*://'
}

echo "== 1. first deploy of a good version"
[ "$(deploy --backend "$good_a" --frontend "$good_a" | tail -n 1)" = 0 ] || fail "good deploy did not exit 0"
[ "$(running_backend)" = "$good_a" ] || fail "backend not on $good_a"

echo "== 2. upgrade the backend only"
[ "$(deploy --backend "$good_b" | tail -n 1)" = 0 ] || fail "upgrade did not exit 0"
[ "$(tag_in_env HAYI_BACKEND_TAG)" = "$good_b" ] || fail ".env backend tag not $good_b"
[ "$(tag_in_env HAYI_FRONTEND_TAG)" = "$good_a" ] || fail "frontend tag changed"
[ "$(running_backend)" = "$good_b" ] || fail "backend not on $good_b"

echo "== 3. a broken backend is rolled back"
[ "$(deploy --backend "$broken" | tail -n 1)" = 1 ] || fail "broken deploy did not exit 1 (rolled back)"
[ "$(tag_in_env HAYI_BACKEND_TAG)" = "$good_b" ] || fail ".env not back on $good_b"
[ "$(running_backend)" = "$good_b" ] || fail "backend not running $good_b after the rollback"

echo "== 4. a tag with no image changes nothing"
before="$("$work/dc.sh" ps -q backend)"
[ "$(deploy --backend "$missing" | tail -n 1)" = 1 ] || fail "missing image did not exit 1"
[ "$(tag_in_env HAYI_BACKEND_TAG)" = "$good_b" ] || fail ".env changed after a failed pull"
[ "$("$work/dc.sh" ps -q backend)" = "$before" ] || fail "backend was restarted after a failed pull"

echo "== 5. a tag that is not a sha is refused"
[ "$(deploy --backend main | tail -n 1)" = 64 ] || fail "non-sha tag not refused"

[ "$(tag_in_env OTHER)" = kept ] || fail "other .env lines changed"
[ "$(stat -c %a "$work/.env" 2>/dev/null || stat -f %Lp "$work/.env")" = 600 ] || fail ".env mode changed"
echo "PASS: deploy.sh deploys, rolls back a broken version and refuses a missing image"
