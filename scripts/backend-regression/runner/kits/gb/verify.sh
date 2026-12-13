#!/usr/bin/env bash
# Usage: bash verify.sh. Run only with the pinned, isolated backend and a fresh Redis namespace.
set -euo pipefail
cd "$(dirname "$0")"
umask 077
name="v4gb-$(openssl rand -hex 6)"
export QA_PASSWORD="Qa7-$(openssl rand -hex 16)"
export VOGLANDER_BOOTSTRAP_ADMIN_PASSWORD="$QA_PASSWORD"
if [[ -e result.json || -e summary.json ]];then
  prev="history/$(date +%Y%m%d-%H%M%S)-$$"; mkdir -p "$prev"
  for f in result.json collection.json summary.json db-check.json events.json process.count peer.txt routes.csv cleanup.json; do
    if [[ -e "$f" ]];then mv "$f" "$prev/";fi
  done
fi
cleanup(){
  local rc=$?
  trap - EXIT
  docker rm -f "$name-run" "$name" "$name-peer" "$name-redis" >/dev/null 2>&1 || true
  if [[ -n "$(docker ps -aq --filter "name=$name")" ]];then
    echo "GB temporary container remains" >&2; exit 11
  fi
  printf '{"isolated":true,"containersRemoved":true,"volumesMountedForWrite":false,"exitCode":%s}\n' "$rc" >cleanup.json
  exit "$rc"
}
trap cleanup EXIT
bash start.sh "$name"
bash run.sh "$name"
python3 audit.py "$name"
