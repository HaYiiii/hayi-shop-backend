#!/usr/bin/env bash
# `docker compose` for the server stack (compose.yaml + compose.server.yaml + deploy/.env), from any directory.
#   deploy/dc.sh up -d --wait      deploy/dc.sh ps      deploy/dc.sh logs -f backend
set -euo pipefail
here="$(cd "$(dirname "$0")" && pwd)"
exec docker compose -f "$here/compose.yaml" -f "$here/compose.server.yaml" --env-file "$here/.env" "$@"
