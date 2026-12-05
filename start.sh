#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")"

if [[ "${1:-}" == "--lan" ]]; then
  export VPS_OPS_HOST="0.0.0.0"
  if [[ -z "${VPS_OPS_TOKEN:-}" ]]; then
    export VPS_OPS_TOKEN="$(python3 -c 'import secrets; print(f"{secrets.randbelow(900000)+100000}")')"
  fi
  echo "LAN access enabled — Access PIN: ${VPS_OPS_TOKEN}"
fi

exec python3 "$(dirname "$0")/server.py"
