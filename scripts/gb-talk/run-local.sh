#!/usr/bin/env bash
# Isolated Linux checkout, already-built source candidate JAR and frontend.
set -Eeuo pipefail
cd "$(dirname "$0")/../.."
: "${VOG_JAR:?absolute patched Voglander JAR}"
: "${ZLM_BIN:?absolute ZLMediaKit MediaServer}"
: "${REDIS_BIN:?absolute redis-server}"
: "${VOG_FRONTEND_DIST:?absolute built Vben dist}"
: "${VOG_PLAYWRIGHT:?absolute frontend root with Playwright installed}"
if [[ "${GB_TALK_API_ONLY:-}" != true ]]; then : "${CHROME:?absolute Chrome executable}"; fi
root="$(mktemp -d)"
export GB_TALK_EVIDENCE="${GB_TALK_EVIDENCE:-$root/evidence}"
mkdir -p "$GB_TALK_EVIDENCE"
export VOG_DB="$root/vog.db" VOG_HOME="$root/home"
export GB_TALK_EVENTS="$GB_TALK_EVIDENCE/device-signal.jsonl"
export GB_TALK_WAV="$root/tone.wav" LAB_PASSWORD="${LAB_PASSWORD:-admin123}"
export GB_TALK_FIXTURE_PASSWORD="$(openssl rand -hex 18)" GB_TALK_ZLM_SECRET="voglander-local-lab"
export VOG_JWT_SECRET="$(openssl rand -hex 32)"
export NO_PROXY="127.0.0.1,localhost" no_proxy="127.0.0.1,localhost"
pids=()
cleanup() { kill "${pids[@]}" 2>/dev/null || true; wait "${pids[@]}" 2>/dev/null || true; }
trap cleanup EXIT
"$REDIS_BIN" --bind 127.0.0.1 --port 16379 --save '' --appendonly no --dir "$root" > "$root/redis.log" 2>&1 & pids+=("$!")
sed 's#^allow_origins=.*#allow_origins=http://127.0.0.1:18181,http://127.0.0.1:18182#' scripts/lab-e2e/zlm.ini > "$root/zlm.ini"
if [[ "${GB_TALK_API_ONLY:-}" != true ]]; then
  "$ZLM_BIN" -c "$root/zlm.ini" -t 2 --affinity=0 > "$root/zlm.log" 2>&1 &
  zlm_pid=$!; pids+=("$zlm_pid")
  ready=false
  for i in {1..40}; do
    if ! kill -0 "$zlm_pid" 2>/dev/null; then break; fi
    if curl --noproxy '*' -sS --max-time 1 http://127.0.0.1:18082/ >/dev/null 2>&1; then ready=true; break; fi
    sleep 0.25
  done
  if [[ "$ready" != true ]]; then
    printf 'ZLMediaKit failed to start before browser testing. Startup log:\n' >&2
    tail -n 40 "$root/zlm.log" >&2
    exit 1
  fi
fi
bash scripts/lab-e2e/run-java.sh --local.sip.server.password="$GB_TALK_FIXTURE_PASSWORD" --local.sip.client.enabled=false \
  --voglander.gb-talk.channels=34020000001320000091/34020000001320000092 --voglander.gb-talk.bind-ip=127.0.0.1 \
  --voglander.gb-talk.media-ip=127.0.0.1 > "$root/voglander.log" 2>&1 & pids+=("$!")
for i in {1..45}; do
  if curl --noproxy '*' -fsS --max-time 2 http://127.0.0.1:18181/lab-e2e/index.html >/dev/null 2>&1; then break; fi
  sleep 1
done
curl --noproxy '*' -fsS --max-time 3 http://127.0.0.1:18181/lab-e2e/index.html >/dev/null
python3 scripts/gb-talk/device.py --duration 120 --zlm-port 18082 > "$GB_TALK_EVENTS" 2>&1 & pids+=("$!")
ffmpeg -nostdin -v error -re -f lavfi -i testsrc2=size=640x360:rate=15 -c:v libx264 -threads 1 -g 15 -bf 0 \
  -profile:v baseline -pix_fmt yuv420p -tune zerolatency -f flv rtmp://127.0.0.1:11935/live/talk_fixture_video \
  > "$root/video.log" 2>&1 & pids+=("$!")
ffmpeg -nostdin -v error -y -f lavfi -i 'sine=frequency=1000:sample_rate=48000:duration=16' \
  -af volume=4 -ac 1 -c:a pcm_s16le "$GB_TALK_WAV"
if [[ "${GB_TALK_API_ONLY:-}" == true ]]; then
  node scripts/gb-talk/api-smoke.mjs
else
  node scripts/gb-talk/browser-smoke.mjs
fi
