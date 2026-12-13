#!/usr/bin/env bash
set -euo pipefail
umask 077
cd "$(dirname "$0")"
name=v4med-$(openssl rand -hex 6)
root=$(pwd)
jar="$VGL_JAR"
expected=$VGL_SHA
[[ "$(shasum -a 256 "$jar"|cut -d' ' -f1)" == "$expected" ]]
d=$root/runs/$name;mkdir -p "$d/node_modules";echo "$d";cp scenarios.json "$d/"
cp summarize.cjs "$d/"
cp run.sh "$d/"
cd "$d";node "$root/compile.cjs" scenarios.json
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
docker run --pull never -d --rm --name "$name-redis" --network none --tmpfs /data:rw,nosuid,noexec,size=32m redis:7.2.11-alpine redis-server --save '' --appendonly no >/dev/null
docker run --pull never -d --rm --name "$name-zlm" --network "container:$name-redis" -v "$root/server.cjs:/server.cjs:ro" node:24-bookworm-slim node /server.cjs >/dev/null
docker run --pull never -d --name "$name" --network "container:$name-redis" -v "$jar:/candidate.jar:ro" -w /runtime -e TOKEN_SECRET="$(openssl rand -hex 40)" -e VOGLANDER_BOOTSTRAP_ADMIN_PASSWORD="$QA_PASSWORD" maven:3.9.11-eclipse-temurin-17 java -XX:TieredStopAtLevel=1 -Xmx695m -XX:ActiveProcessorCount=2 -jar /candidate.jar --server.port=19091 --local.sip.client.ip=127.0.0.1 --logging.level.root=WARN >/dev/null
bash "$root/ready.sh" "$name"
rc=0; bash run.sh "$name" result.json || rc=1
python3 - <<'CHECK' || rc=1
import json,hashlib
from pathlib import Path
r=json.loads(Path("result.json").read_bytes())
sizes=[s for x in json.load(open("scenarios.json"))["groups"].values() for s in x]
assert r["requests"]==len(sizes)==len(r["executions"])==88
assert all(e["assertions"]>=2 and e["status"]==s["status"] and ("code" not in s or s["code"]==e["code"]) and not e["failed"] for s,e in zip(sizes,r["executions"]))
assert r["assertions"]==263 and not r["failures"]
assert r["scenarioSHA256"]==hashlib.sha256(Path("scenarios.json").read_bytes()).hexdigest()
CHECK
docker logs "$name-zlm"  > peer.log
: # private diagnostics excluded
if test -f "$root/audit.py";then python3 "$root/audit.py" "$name" || rc=1; fi
exit "$rc"
