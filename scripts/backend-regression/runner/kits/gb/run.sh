#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")"
umask 077
name=${1:?}; [[ "$name" =~ ^v4gb-[a-z0-9]{3,20}$ ]]
[[ "$(docker inspect -f '{{.HostConfig.NetworkMode}}' "$name-redis")" == none ]]
[[ "$(docker inspect -f '{{.HostConfig.NetworkMode}}' "$name")" == "container:$(docker inspect -f '{{.Id}}' "$name-redis")" ]]
modules=${V4_NEWMAN:-$VGL_NEWMAN}
[[ -x "$modules/.bin/newman" ]]
mkdir -p node_modules
node compile.cjs scenarios.json
docker exec -i "$name-peer" sh -ec 'cat >/tmp/watch.py' <watch.py
docker exec -d -e QA_PASSWORD "$name-peer" sh -ec 'python /tmp/watch.py > /tmp/watch-log 2>&1 || touch /tmp/watch-err'
docker run --pull never --rm --name "$name-run" -e QA_PASSWORD --network "container:$name-redis" -v "$PWD:/work:ro" -v "$modules:/work/node_modules:ro"   -w /work --tmpfs /report:rw,noexec,nosuid,size=128m node:24-bookworm-slim sh -ec '
  rc=0
  node_modules/.bin/newman run collection.json --env-var qaPassword="$QA_PASSWORD" --reporters json --reporter-json-export /report/data.json --timeout-request 24000 --timeout-script 12000 --ignore-redirects >/dev/null 2>&1 || rc=$?
  node summarize.cjs /report/data.json "$rc"
' > result.json
python3 - <<'PY'
import json
data=json.load(open('result.json')); groups=json.load(open('scenarios.json'))['groups']
steps=[s for g in groups.values() for s in g]
print('GB groups',len(groups),'requests',data['requests'],'assertions',data['assertions'],'failures',len(data['failures']))
for f in data['failures'][:20]:
 i=f['step']
 if i:print('step',i,steps[i-1]['label'],f['kind'],data['executions'][i-1])
PY
docker exec "$name-peer" cat /tmp/events.json >events.json
docker logs "$name-peer" 2>&1 | grep -E '^(zlm |media |gateway-received |sip |uplink )' >peer.txt
docker exec "$name" cat /runtime/ffmpeg.calls | wc -l |tr -d " " >process.count
