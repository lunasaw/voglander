#!/usr/bin/env bash
set -Eeuo pipefail
here=$(cd "$(dirname "$0")" && pwd)
cd "$here/../.."
: "${ZLM_BIN:?set the absolute path to the ZLMediaKit executable}"
: "${ONVIF_SERVER_JAR:?set the absolute path to onvif-server-0.1.2.jar}"
: "${REDIS_BIN:=$(command -v redis-server)}"
reports=${CASCADE_REPORT_DIR:-${TMPDIR:-/tmp}}
mkdir -p "$reports"
run=$(mktemp -d "$reports/onvif-cascade.XXXXXX")
echo "Evidence: $run"
export CASCADE_EVIDENCE="$run" VOG_HOME="$run/home" VOG_DB="$run/vog.db" VOG_JWT_SECRET="$(openssl rand -hex 32)" CASCADE_TEST_PASSWORD="$(openssl rand -hex 14)" NO_PROXY=127.0.0.1,localhost no_proxy=127.0.0.1,localhost LAB_AUTO_PUSH=false
export CASCADE_AUTH_ACCOUNT=34020000002000000099 CASCADE_GLOBAL_CLIENT_ID=34020000002000000098
mkdir -p "$VOG_HOME"
pids=(); cleanup() { kill "${pids[@]}" 2>/dev/null || true; wait "${pids[@]}" 2>/dev/null || true; }; trap cleanup EXIT
"$REDIS_BIN" --bind 127.0.0.1 --port 16379 --save '' --appendonly no --dir "$run" >"$run/redis.log" 2>&1 & pids+=("$!")
cp scripts/lab-e2e/zlm.ini "$run/zlm.ini"
"$ZLM_BIN" -c "$run/zlm.ini" -t 2 --affinity=0 >"$run/zlm.log" 2>&1 & pids+=("$!")
bash scripts/lab-e2e/run-java.sh --local.sip.client.enabled=true --voglander.protocol-lab.enabled=false --voglander.onvif.allowed-subnets=127.0.0.1/32 >"$run/application.log" 2>&1 & pids+=("$!")
for i in {1..50}; do
    if curl -fsS --max-time 2 http://127.0.0.1:18181/lab-e2e/index.html >/dev/null 2>&1; then break; fi
    sleep 1
done
curl -fsS --max-time 3 http://127.0.0.1:18181/lab-e2e/index.html > /dev/null
ffmpeg -nostdin -v error -re -f lavfi -i testsrc2=size=320x180:rate=15 -c:v libx264 -threads 1 -g 15 -bf 0 -profile:v baseline -pix_fmt yuv420p -tune zerolatency -f flv rtmp://127.0.0.1:11935/live/onvif-fixture >"$run/video.log" 2>&1 & pids+=("$!")
java -jar "$ONVIF_SERVER_JAR" --bind 127.0.0.1 --http-port 38093 --discovery-port 0 --name "Cascade fixture" --main-rtsp rtsp://127.0.0.1:18554/live/onvif-fixture --sub-rtsp rtsp://127.0.0.1:18554/live/onvif-fixture >"$run/camera.log" 2>&1 & pids+=("$!")
for i in {1..15}; do
  if curl -sS --max-time 1 http://127.0.0.1:38093/onvif/device_service >/dev/null 2>&1; then break; fi
  sleep 1
done
python3 "$here/onvif_upper.py" | tee "$run/upper-wire.jsonl"
