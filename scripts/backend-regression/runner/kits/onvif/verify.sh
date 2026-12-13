#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")"
umask 077
name=v4on-$(openssl rand -hex 6)
selected=scenarios.json
if [[ ${1:-} = --repro ]];then selected=repro.json;fi
[[ -s $selected ]]
base=$PWD
work=$base/runs/$name
mkdir -p "$work/node_modules"
cp "$selected" "$work/scenarios.json"
cp run.cjs probe.cjs "$work"
echo "$name $selected"
(cd "$work"; node "$base/../../coverage-1213/compile.cjs" scenarios.json)
trap 'bash "$base/runtime.sh" "$name" remove' EXIT
bash runtime.sh "$name" start
cd "$work"
docker exec "$name" sh -ec 'if [ -f /clips/candidate.jar ];then sha256sum /clips/candidate.jar;else sha256sum /opt/voglander/voglander.jar;fi' > candidate.sha256
if [[ -n ${CANDIDATE_JAR:-} ]];then [[ $(shasum -a 256 "$CANDIDATE_JAR"|cut -d" " -f1) = $(cut -d" " -f1 candidate.sha256) ]];fi
python3 "$base/audit.py" "$name" before
bash "$base/runtime.sh" "$name" check
export qaPassword="$(docker exec "$name" printenv VOGLANDER_BOOTSTRAP_ADMIN_PASSWORD)"
export qaCameraPassword="$(docker exec "$name-cam" printenv ONVIF_LAB_PASSWORD)"
docker run --pull never --rm --network "container:$name-net" -e qaPassword -e qaCameraPassword -v "$name-recording:/camera-only:ro" -v "$work:/work:ro" -v "$VGL_NEWMAN:/work/node_modules:ro" -w /work node:24-bookworm-slim node run.cjs >result.json
unset qaPassword qaCameraPassword
docker exec "$name" curl -fsS http://127.0.0.1:19192/audit > peer.json
rc=0
python3 "$base/audit.py" "$name" after || rc=1
python3 - <<'PY' || rc=1
import json
def load(f):return json.load(open(f+'.json'))
r=load('result')
g=load('scenarios')['groups']
l=[(n,s) for n,v in g.items() for s in v]
print('scenarios',len(g),'requests',r['requests'],'assertions',r['assertions'],'failures',len(r['failures']))
for v in r['failures']:
 if v['step']:
    n,s=l[v['step']-1];k=r['executions'][v['step']-1]
    print(v['step'],n,s['label'],k['status'],k['code'],v['kind'],v['test'])
print('fixture',load('peer'))
assert r['exitCode']==0 and not r['failures'] and r['requests']==len(l)==len(r['executions']) and all(v['assertions'] for v in r['executions'])
PY
bash "$base/runtime.sh" "$name" remove
trap - EXIT
printf '%s\n' '{"containersRemoved":true,"volumeRemoved":true}' > teardown.json
python3 "$base/report.py" "$work" || rc=1
if [[ "$selected" = scenarios.json ]];then
 for report in result.json summary.json before.json after.json peer.json teardown.json readiness.json coverage.csv candidate.sha256;do
   cp "$work/$report" "$base/$report.tmp-$name" && mv "$base/$report.tmp-$name" "$base/$report"
 done
 echo "$name" > "$base/latest.txt"
fi
exit "$rc"
