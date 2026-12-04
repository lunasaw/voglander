#!/usr/bin/env bash
# Start/restart only the local Java application; Redis, ZLM and synthetic
# fixtures must already run on the isolated loopback lab.
set -Eeuo pipefail
cd "$(dirname "$0")/../../.."
: "${VOG_DATA_DIR:?Set the disposable lab data directory}"
: "${VOG_ADMIN_PASSWORD:?Set the lab admin password}"
: "${VOG_TEST_SIP_PASSWORD:?Set the lab SIP password}"
: "${VOG_VISION_INTERNAL_TOKEN:?Set the lab worker token}"
[[ ${VOG_MEDIA_IP:-} == 127.0.0.1 && "${VOG_DATA_DIR%/}" == */vision-recovery-lab-* ]] || {
  printf '%s\n' 'Use an isolated 127.0.0.1 deployment with a seeded vision-recovery-lab-* data directory' >&2
  exit 2
}
export SERVER_ADDRESS=127.0.0.1 LOCAL_SIP_SERVER_LISTEN_IP=127.0.0.1
export VOG_SOAK_CONTROL
VOG_SOAK_CONTROL=$(mktemp -d)
backend=
test_pid=
cleanup() {
  if [[ -n $test_pid ]]; then kill "$test_pid" 2>/dev/null || true; fi
  if [[ -n $backend ]]; then kill "$backend" 2>/dev/null || true; wait "$backend" 2>/dev/null || true; fi
  rm -f "$VOG_SOAK_CONTROL/restart-backend.request" "$VOG_SOAK_CONTROL/restart-backend.ready"
  rmdir "$VOG_SOAK_CONTROL"
}
trap cleanup EXIT
launch() {
  bash deploy/single-site/start.sh >> "$VOG_DATA_DIR/recovery-backend.private.log" 2>&1 &
  backend=$!
  for _ in {1..75}; do
    kill -0 "$backend" 2>/dev/null || return 1
    if curl --noproxy '*' -fsS --max-time 2 http://127.0.0.1:18181/api/v1/health >/dev/null 2>&1; then return 0; fi
    sleep 1
  done
  return 1
}
if curl --noproxy '*' -fsS --max-time 2 http://127.0.0.1:18181/api/v1/health >/dev/null 2>&1; then
  printf '%s\n' 'An app is already listening on the lab HTTP port; refusing to start' >&2
  exit 2
fi
launch
python3 deploy/single-site/tests/vision-task-recovery-e2e.py &
test_pid=$!
while kill -0 "$test_pid" 2>/dev/null; do
  if [[ -f "$VOG_SOAK_CONTROL/restart-backend.request" && ! -f "$VOG_SOAK_CONTROL/restart-backend.ready" ]]; then
    kill "$backend"
    wait "$backend" || true
    launch
    touch "$VOG_SOAK_CONTROL/restart-backend.ready"
  fi
  sleep 1
done
wait "$test_pid"
