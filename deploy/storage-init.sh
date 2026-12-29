#!/bin/sh
# Bucket setup for deploy/compose.server.yaml (BE #196, Decision AF1, BG1). Runs once per `up` in a curl container,
# straight against SeaweedFS (no Caddy, no TLS), with the backend's S3 keys:
#   1. creates the public and the private bucket (409 = already there, so a re-run is harmless);
#   2. writes a probe object to each and proves the rules: anonymous GET is 200 on the public bucket and 403 on the
#      private one; then deletes the probes.
# Any failure exits non-zero, and the backend (which waits for this container) does not start.
set -eu

sig() { curl -s -o /dev/null -w '%{http_code}' --aws-sigv4 "aws:amz:$REGION:s3" --user "$AK:$SK" "$@"; }
anon() { curl -s -o /dev/null -w '%{http_code}' "$@"; }

for bucket in "$PUBLIC_BUCKET" "$PRIVATE_BUCKET"; do
	code=000
	i=0
	while [ "$i" -lt 60 ]; do
		code=$(sig -X PUT "$S3/$bucket" || true)
		[ "$code" = 200 ] || [ "$code" = 409 ] && break
		i=$((i + 1))
		sleep 2
	done
	if [ "$code" != 200 ] && [ "$code" != 409 ]; then
		echo "bucket $bucket: not created (last HTTP $code); check the S3 keys in deploy/.env against deploy/s3.json" >&2
		exit 1
	fi
	echo "bucket $bucket: ready ($code)"
done

probe=".storage-init-probe"
check() { # bucket, expected anonymous GET status
	put=$(sig -X PUT -H 'Content-Type: text/plain' --data-binary 'probe' "$S3/$1/$probe")
	if [ "$put" != 200 ]; then
		echo "bucket $1: probe upload failed (HTTP $put)" >&2
		exit 1
	fi
	got=$(anon "$S3/$1/$probe")
	sig -X DELETE "$S3/$1/$probe" > /dev/null || true
	if [ "$got" != "$2" ]; then
		echo "bucket $1: anonymous GET returned $got, expected $2; fix the anonymous identity in deploy/s3.json" >&2
		exit 1
	fi
	echo "bucket $1: anonymous GET $got as expected"
}
check "$PUBLIC_BUCKET" 200
check "$PRIVATE_BUCKET" 403
