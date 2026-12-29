#!/usr/bin/env bash
# Checks that the backend sees the real client IP through Caddy and customer-web (Decision AU3, W9; BE #197).
# The deploy workflow first sends, from the runner, one failed customer login to https://shop.<host> with a forged
# X-Forwarded-For and a unique User-Agent. Then, over SSH, it runs:
#
#   deploy/check-client-ip.sh <user agent marker> <expected ip>
#
# <expected ip> is the runner's address as SSH sees it. The backend records the failed login as a security event
# (LOGIN_FAILED) with the address it resolved; it must be the runner's, never the forged one.
set -euo pipefail

usage="usage: deploy/check-client-ip.sh <user agent marker> <expected ip>"
marker="${1:?$usage}"
expected="${2:?$usage}"
[[ "$marker" =~ ^[A-Za-z0-9._/-]+$ ]] || { echo "marker must be [A-Za-z0-9._/-]" >&2; exit 64; }
here="$(cd "$(dirname "$0")" && pwd)"

# shellcheck disable=SC2016 # expanded by the shell inside the mysql container
seen="$("$here/dc.sh" exec -T mysql sh -c 'mysql -N -B -u"$MYSQL_USER" -p"$MYSQL_PASSWORD" "$MYSQL_DATABASE" 2>/dev/null' \
	<<< "SELECT ip_address FROM iam_security_event WHERE user_agent = '$marker' ORDER BY occurred_at DESC LIMIT 1;")"

if [ -z "$seen" ]; then
	echo "client IP: no security event with User-Agent $marker (did the login reach the backend?)" >&2
	exit 1
fi
if [ "$seen" != "$expected" ]; then
	echo "client IP: backend saw $seen, expected $expected. Check Caddy, customer-web and HAYI_RATE_LIMIT_TRUSTED_PROXIES" >&2
	exit 1
fi
echo "client IP: backend saw $seen as expected"
