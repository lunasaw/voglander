#!/usr/bin/env bash
set -euo pipefail
node "$src/compile.cjs" scenarios.json
docker run --pull never --rm --name "$name-run" --network "container:$net" -e QA_PASSWORD   -v "$PWD/collection.json:/work/collection.json:ro" -v "$PWD/scenarios.json:/work/scenarios.json:ro" -v "$modules:/work/node_modules:ro" -v "$src/summarize.cjs:/summarize.cjs:ro"   -w /work --tmpfs /report:rw,noexec,nosuid,size=128m "$node_image" sh -ec '
  rc=0
  node_modules/.bin/newman run collection.json --env-var qaPassword="$QA_PASSWORD" --reporters json --reporter-json-export /report/data.json --timeout-request 25000 --timeout-script 12000 --ignore-redirects >/dev/null 2>&1 || rc=$?
  node /summarize.cjs /report/data.json "$rc"
' >result.json
