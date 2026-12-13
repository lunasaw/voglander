#!/usr/bin/env bash
set -euo pipefail
umask 077
cd "$(dirname "$0")"
out=${1:-"runs/$(date +%Y%m%d-%H%M%S)-$$"}
mkdir -p "$(dirname "$out")"
mkdir "$out"
out=$(cd "$out" && pwd)
cp scenarios.json "$out/scenarios.json"
modules=${V4_NEWMAN:-$VGL_NEWMAN}
[[ -x "$modules/.bin/newman" ]]
src="$PWD"
source runtime.sh
start_cloud_fixture
docker exec "$name" curl -fsS --max-time 45 http://127.0.0.1:19091/v3/api-docs >"$out/source.json"
python3 openapi.py "$out/source.json" "$out/openapi.json"
shasum -a 256 "$out/source.json" |cut -d' ' -f1 >"$out/source.sha256"
rm "$out/source.json"
rc=0
if [[ ${V4_PROVE_REPRO:-0} = 1 ]];then
  mkdir "$out/minimal"
  if ( out="$out/minimal"; source "$src/repro-run.sh" );then
    echo "GB Cloud minimal reproduction passed"
  else
    echo "GB Cloud minimal reproduction failed"
    rc=1
  fi
fi
cd "$out"
source "$src/newman.sh"
python3 "$src/audit.py" || rc=1
exit "$rc"
