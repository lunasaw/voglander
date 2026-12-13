#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")"
umask 077
name=${1:?isolated name required}
out=${2:-result-$(date +%Y%m%d-%H%M%S)-$$.json}
[[ ! -e "$out" ]] || { echo '结果文件已存在，请指定新文件' >&2; exit 2; }
[[ "$(docker inspect -f '{{.HostConfig.NetworkMode}}' "$name-redis")" == none ]]
[[ "$(docker inspect -f '{{.HostConfig.NetworkMode}}' "$name")" == "container:$(docker inspect -f '{{.Id}}' "$name-redis")" ]]
tmp=$(mktemp "$out.XXXXXX")
trap 'rm -f "$tmp"' EXIT
docker run --pull never --rm --network "container:$name" -e QA_PASSWORD -v "$PWD:/work:ro" -v "$VGL_NEWMAN:/work/node_modules:ro" -w /work --tmpfs /report:rw,noexec,nosuid,size=256m node:24-bookworm-slim sh -c '
  rc=0
  node_modules/.bin/newman run collection.json --env-var qaPassword="$QA_PASSWORD" --reporters json --reporter-json-export /report/data.json --timeout-request 25000 --timeout-script 10000 --ignore-redirects >/dev/null 2>&1 || rc=$?
  node summarize.cjs /report/data.json "$rc"
' >"$tmp"
mv "$tmp" "$out"
python3 - "$out" <<'PY'
import json,sys
data=json.load(open(sys.argv[1]))
print(json.dumps({k:v for k,v in data.items() if k in ('requests','assertions','failures','exitCode')},ensure_ascii=False))
sys.exit(int(data['exitCode']!=0 or bool(data['failures']) or not data['requests'] or not data['assertions']))
PY
