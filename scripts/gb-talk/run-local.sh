#!/usr/bin/env bash
# Isolated loopback test using an already-built candidate JAR and frontend.
set -Eeuo pipefail
umask 077
cd "$(dirname "$0")/../.."
: "${VOG_JAR:?absolute patched Voglander JAR}"
: "${REDIS_BIN:?absolute redis-server}"
if [[ "${GB_TALK_API_ONLY:-}" != true ]]; then
  : "${ZLM_BIN:?absolute ZLMediaKit MediaServer}"
  : "${VOG_FRONTEND_DIST:?absolute built Vben dist}"
  : "${VOG_PLAYWRIGHT:?absolute frontend root with Playwright installed}"
  : "${CHROME:?absolute Chrome executable}"
fi
root="$(mktemp -d "${TMPDIR:-/tmp}/voglander-talk.XXXXXXXX")"
export GB_TALK_EVIDENCE="${GB_TALK_EVIDENCE:-$(mktemp -d "${TMPDIR:-/tmp}/talk-evidence.XXXXXXXX")}"
mkdir -p "$GB_TALK_EVIDENCE"
export VOG_DB="$root/vog.db" VOG_HOME="$root/home"
export GB_TALK_EVENTS="$GB_TALK_EVIDENCE/device-signal.jsonl"
export GB_TALK_WAV="$root/tone.wav" LAB_PASSWORD="${LAB_PASSWORD:-admin123}"
export GB_TALK_FIXTURE_PASSWORD="$(openssl rand -hex 18)" GB_TALK_ZLM_SECRET="$(openssl rand -hex 24)"
export VOG_JWT_SECRET="$(openssl rand -hex 32)"
export NO_PROXY="127.0.0.1,localhost" no_proxy="127.0.0.1,localhost"
pids=()
cleanup() {
  kill "${pids[@]}" 2>/dev/null || true
  wait "${pids[@]}" 2>/dev/null || true
  rm -rf -- "$root"
}
trap cleanup EXIT
printf 'GB talk evidence: %s\n' "$GB_TALK_EVIDENCE" >&2
"$REDIS_BIN" --bind 127.0.0.1 --port 28788 --save '' --appendonly no --dir "$root" > "$root/redis.log" 2>&1 & pids+=("$!")
if [[ "${GB_TALK_API_ONLY:-}" != true ]]; then
  python3 - <<'PY' > "$root/zlm.ini"
import os
from pathlib import Path
print(Path("scripts/gb-talk/zlm.ini.in").read_text().replace("@ZLM_SECRET@", os.environ["GB_TALK_ZLM_SECRET"]), end="")
PY
  "$ZLM_BIN" -c "$root/zlm.ini" -t 2 --affinity=0 > "$root/zlm.log" 2>&1 &
  zlm_pid=$!; pids+=("$zlm_pid")
  ready=false
  for i in {1..40}; do
    if ! kill -0 "$zlm_pid" 2>/dev/null; then break; fi
    if curl --noproxy '*' -sS --max-time 1 http://127.0.0.1:28783/ >/dev/null 2>&1; then ready=true; break; fi
    sleep 0.25
  done
  if [[ "$ready" != true ]]; then
    printf 'ZLMediaKit failed to start before browser testing. Startup log:\n' >&2
    tail -n 40 "$root/zlm.log" | grep -viE "secret|token|password" >&2 || true
    exit 1
  fi
fi
(
  cd "$root"
  export LOCAL_SIP_SERVER_PASSWORD="$GB_TALK_FIXTURE_PASSWORD" LOCAL_ZLM_SECRET="$GB_TALK_ZLM_SECRET"
  exec java -Duser.home="$VOG_HOME" -jar "$VOG_JAR" \
    --spring.profiles.active=dev,repo,inte --server.address=127.0.0.1 --server.port=28781 \
    --spring.data.redis.host=127.0.0.1 --spring.data.redis.port=28788 --gateway.gb28181.store.redis.port=28788 \
    "--spring.datasource.dynamic.datasource.master.url=jdbc:sqlite:$VOG_DB?journal_mode=WAL&busy_timeout=5000" \
    --local.sip.server.ip=127.0.0.1 --local.sip.server.listen-ip=127.0.0.1 --local.sip.server.port=28789 \
    --local.sip.client.enabled=false --local.sip.client.port=28790 --local.sip.client.listen-ip=127.0.0.1 \
    --local.sip.client.domain=127.0.0.1 --local.gateway.node-id=gb-talk-ci \
    --local.zlm.host=127.0.0.1 --local.zlm.port=28783 --local.zlm.server-id=zlm-lab \
    --voglander.gb-talk.channels=34020000001320000091/34020000001320000092 \
    --voglander.gb-talk.bind-ip=127.0.0.1 --voglander.gb-talk.media-ip=127.0.0.1 \
    --voglander.gb-talk.port-range=31764-31779
) > "$root/voglander.log" 2>&1 &
app_pid=$!; pids+=("$app_pid")
health=http://127.0.0.1:28781/api/v1/health
for i in {1..65}; do
  if ! kill -0 "$app_pid" 2>/dev/null; then echo "Voglander exited before startup" >&2; exit 1; fi
  if curl --noproxy '*' -fsS --max-time 2 "$health" >/dev/null 2>&1; then break; fi
  sleep 1
done
curl --noproxy '*' -fsS --max-time 3 "$health" >/dev/null
python3 scripts/gb-talk/device.py --duration 120 --platform-port 28789 --sip-port 28791 --audio-port 28792 --zlm-port 28783 > "$GB_TALK_EVENTS" 2>&1 & pids+=("$!")
if [[ "${GB_TALK_API_ONLY:-}" == true ]]; then
  node scripts/gb-talk/api-smoke.mjs
else
  ffmpeg -nostdin -v error -re -f lavfi -i testsrc2=size=640x360:rate=15 -c:v libx264 -threads 1 -g 15 -bf 0 \
    -profile:v baseline -pix_fmt yuv420p -tune zerolatency -f flv rtmp://127.0.0.1:28784/live/talk_fixture_video \
    > "$root/video.log" 2>&1 & pids+=("$!")
  ffmpeg -nostdin -v error -y -f lavfi -i 'sine=frequency=1000:sample_rate=48000:duration=16' \
    -af volume=4 -ac 1 -c:a pcm_s16le "$GB_TALK_WAV"
  node scripts/gb-talk/browser-smoke.mjs
fi
