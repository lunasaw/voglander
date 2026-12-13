#!/usr/bin/env bash
set -eu
cd "$(dirname "$0")"
name=${1:?isolated name required}
for i in {1..420}; do
    if docker exec "$name" curl -sf --max-time 20 http://127.0.0.1:19091/v3/api-docs > api.json.tmp; then
        python3 -m json.tool api.json.tmp >/dev/null
        mv api.json.tmp api.json
        python3 routes.py "$name"
        exit 0
    fi
    sleep 1
done
exit 1
