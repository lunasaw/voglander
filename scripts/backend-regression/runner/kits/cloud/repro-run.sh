#!/usr/bin/env bash
set -euo pipefail
python3 - "$out" <<'PY'
from pathlib import Path
import hashlib,json,sys
a=json.load(open('scenarios.json')); b=json.load(open('repro.json'))
assert b['sourceSHA256']==hashlib.sha256(Path('scenarios.json').read_bytes()).hexdigest()
assert b['sourceSteps']==[4,8,11,12,13,14,15,24]
assert len(b['groups'])==1
for k,v in b['groups'].items():assert v==[a['groups'][k][i-1]for i in b['sourceSteps']]
(Path(sys.argv[1])/'scenarios.json').write_bytes(Path('repro.json').read_bytes())
PY
cd "$out"
source "$src/newman.sh"
python3 - <<'PY'
import json,hashlib,sys
from pathlib import Path
a=json.load(open('result.json'))
assert a['requests']==8==len(a['executions'])
assert a['scenarioSHA256']==hashlib.sha256(Path('scenarios.json').read_bytes()).hexdigest()
print('repro',a['requests'],'requests',a['assertions'],'assertions',len(a['failures']),'failures')
sys.exit(int(a['exitCode']!=0 or bool(a['failures']) or any(i['failed']or i['assertions']<2 for i in a['executions'])))
PY
