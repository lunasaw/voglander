#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")"
umask 077
name="vog218-v4-$(openssl rand -hex 6)"
[[ -z $(docker ps -aq --filter "name=$name") ]] || exit 2
cleanup(){
  local old_rc=$?
  trap - EXIT
  docker rm -fv "$name-zlm" "$name" "$name-redis" >/dev/null 2>&1 || true
  local left
  left=$(docker ps -aq --filter "name=$name") || exit 11
  [[ -z "$left" ]] || exit 11
  printf '%s\n' '{"containersRemoved":true,"isolated":true}' > teardown.json
  exit "$old_rc"
}
trap cleanup EXIT
test "$(shasum -a 256 "$VGL_JAR" |cut -d" " -f1)" = "$VGL_SHA"
mkdir -p node_modules
node compile.cjs scenarios.json
bash start.sh "$name"
bash mock.sh "$name"
for i in {1..45};do
 if docker exec "$name" curl -fsS --max-time 3 http://127.0.0.1:19192/index/api/getApiList | grep -q listRtpServer; then break;fi
 [[ $i != 45 ]] || exit 2
 sleep 1
done
python3 audit.py "$name" before
rc=0
bash run.sh "$name" result.json || rc=1
bash sse.sh "$name" > sse.json || rc=1
bash cleanup.sh "$name" > cleanup.json || rc=1
bash observe.sh "$name" > logout.json || rc=1
python3 audit.py "$name" after || rc=1
docker logs "$name-zlm" 2>&1 | grep -E '^[A-Z]+ /index/api/' |sort -u > sdk.txt
for path in addFFmpegSource addStreamPusherProxy getAllSession;do grep -F "/index/api/$path" sdk.txt || rc=1; done
python3 analyse.py result.json
python3 coverage.py result.json
python3 - <<'PY'
import json
from pathlib import Path
from route_evidence import core_routes
r=json.load(open('result.json'))
assert r['requests']==len(r['executions'])==len([s for a in json.load(open("scenarios.json"))["groups"].values() for s in a]) and r["assertions"]==3612 and all(i['assertions'] for i in r['executions'])
core_routes(json.load(open('coverage.json')), Path('../../coverage-1213/routes.csv'))
PY
exit "$rc"
