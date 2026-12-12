#!/bin/bash
set -euo pipefail
cd "$(dirname "$0")"
file=${1:?usage: restore.sh <dump file>}
dc() { docker compose -f docker-compose.prod.yml --env-file .env --env-file tags.env "$@"; }
dc stop backend worker
dc exec -T postgres pg_restore -U postgres -d virtual_office --clean --if-exists --no-owner < "$file"
dc start backend worker
