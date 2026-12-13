#!/usr/bin/env bash
set -euo pipefail
umask 077
cd "$(dirname "$0")"
out=${1:-.}
[[ "$out" == "." || "$out" =~ ^[a-zA-Z0-9][a-zA-Z0-9._-]*$ ]]
mkdir -p "$out"
[[ ! -f "$out/result.json" ]] || { echo "Existing report would be overwritten";exit 1; }
name=v4biz-$(openssl rand -hex 6)
cleanup(){
  docker rm -f "$name" "$name-redis" >/dev/null 2>&1 || :
  [[ -z "$(docker ps -aq --filter "name=$name")" ]]
}
trap cleanup EXIT
export QA_PASSWORD="$(openssl rand -hex 20)"
if [[ -n "${VGL_JAR:-}" ]];then
  [[ -f "$VGL_JAR" && "${VGL_SHA:-}" =~ ^[a-f0-9]{64}$ ]] || { echo "Explicit VGL_JAR requires pinned VGL_SHA"; exit 1; }
fi
FAULT_DELETE=1 bash start.sh "$name"
rc=0
bash execute.sh "$name" scenarios.json "$out/result.json" || rc=1
python3 audit.py "$name" "$out" || rc=1
cleanup
trap - EXIT
python3 - "$out" <<'PY'
from pathlib import Path
import json,sys
Path(sys.argv[1],"cleanup.json").write_text(json.dumps(dict(isolated=True,temporaryVolumes=0,backendRemoved=True,redisRemoved=True))+'\n')
PY
if [[ -f "$out/db-check.json" && -s "$out/result.json" && -f ../../coverage-1213/gaps.csv ]]; then
  python3 compare.py "$out" || rc=1
fi
exit "$rc"
