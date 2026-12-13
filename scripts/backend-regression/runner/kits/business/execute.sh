#!/usr/bin/env bash
set -euo pipefail
umask 077
cd "$(dirname "$0")"
name=${1:?}; [[ $name =~ ^v4biz-[a-z0-9-]+$ ]]
sourceFile=${2:-scenarios.json}
outFile=${3:-result.json}
[[ $(docker inspect -f '{{.HostConfig.NetworkMode}}' "$name-redis") == none ]]
[[ $(docker inspect -f '{{.HostConfig.NetworkMode}}' "$name") == "container:$(docker inspect -f '{{.Id}}' "$name-redis")" ]]
[[ ! -f "$outFile" ]] || { echo "Choose new evidence path"; exit 1; }
node compile.cjs "$sourceFile" "${outFile%.json}-collection.json"
modules="${VGL_NEWMAN:?}"
[[ -x "$modules/.bin/newman" ]]
docker run --pull never --rm --network "container:$name-redis" \
  -v "$PWD/$sourceFile:/work/scenarios.json:ro" -v "$PWD/${outFile%.json}-collection.json:/work/collection.json:ro" \
  -v "$PWD/vgl-synthetic.jpg:/work/vgl-synthetic.jpg:ro" -v "$PWD/summarize.cjs:/work/summarize.cjs:ro" \
  -v "$modules:/work/node_modules:ro" -e QA_PASSWORD="${QA_PASSWORD:?}" -e DIAG="${DIAG:-0}" \
  --tmpfs /report:rw,noexec,nosuid,size=100m -w /work node:24-bookworm-slim sh -ec '
  rc=0
  node_modules/.bin/newman run collection.json --env-var qaPassword="$QA_PASSWORD" --working-dir /work --no-insecure-file-read --reporters json --reporter-json-export /report/data.json --timeout-request 20000 --timeout-script 10000 --ignore-redirects >/dev/null 2>&1 || rc=$?
  if [ "$DIAG" = 1 ];then
    node -e "for (const a of require(\"/report/data.json\").run.failures) console.error(a.cursor.position+1,a.error.test,a.error.message.slice(0,160))" >&2
  fi
  node summarize.cjs /report/data.json "$rc"
' > "$outFile"
python3 - "$sourceFile" "$outFile" <<'PY'
import json,sys
src,out=sys.argv[1:]
a=json.load(open(out));g=json.load(open(src))['groups'];l=[(n,i,s) for n,ss in g.items() for i,s in enumerate(ss,1)]
print('groups',len(g),'requests',a['requests'],'assertions',a['assertions'],'failures',len(a['failures']))
for e in a['executions']:
 if e['failed']:
  n,i,s=l[e['step']-1];print(n,i,s['method'],s['path'],e['status'],e['code'],e['failed'])
assert not a['exitCode'] and a['requests']==len(l)==len(a['executions']) and not a['failures'] and all(e['assertions'] for e in a['executions'])
PY
