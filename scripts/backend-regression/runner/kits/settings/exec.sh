#!/usr/bin/env bash
set -euo pipefail
umask 077
home=$(cd "$(dirname "$0")" && pwd)
name=$1
[[ "$name" = bs-* ]]
[[ $(docker inspect -f '{{.HostConfig.NetworkMode}}' "$name-redis") == none ]]
[[ $(docker inspect -f '{{.HostConfig.NetworkMode}}' "$name") == "container:$(docker inspect -f '{{.Id}}' "$name-redis")" ]]
mkdir -p node_modules
node "$home/compile.cjs" scenarios.json
docker run --pull never --rm --network "container:$name-redis" -e QA_PASSWORD -v "$PWD:/work:ro" -v "$VGL_NEWMAN:/work/node_modules:ro" -v "$home/summarize.cjs:/summarize.cjs:ro" -w /work --tmpfs /report:rw,noexec,nosuid,size=150m node:24-bookworm-slim sh -c '
  rc=0
  node_modules/.bin/newman run collection.json --env-var qaPassword="$QA_PASSWORD" --reporters json --reporter-json-export /report/data.json --timeout-request 25000 --timeout-script 10000 --ignore-redirects >/dev/null 2>&1 || rc=$?
  node /summarize.cjs /report/data.json "$rc"
' >result.json
python3 - <<'PY'
import json
a=json.load(open('result.json'));g=json.load(open('scenarios.json'))['groups'];l=[(n,i,s) for n,ss in g.items() for i,s in enumerate(ss,1)]
print('groups',len(g),'requests',a['requests'],'assertions',a['assertions'],'failures',len(a['failures']))
for e in a['executions']:
 if e['failed']:
  n,i,s=l[e['step']-1];print(n,i,s['method'],s['path'],e['status'],e['code'],e['failed'])
assert not a['exitCode'] and a['requests']==len(l)==len(a['executions']) and not a['failures'] and all(e['assertions'] for e in a['executions'])
PY
