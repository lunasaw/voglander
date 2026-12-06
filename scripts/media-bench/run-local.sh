#!/usr/bin/env bash
# Starts fresh fixtures on this machine only; never point a benchmark at a shared site.
set -Eeuo pipefail
cd "$(dirname "$0")/../.."
for key in VOG_JAR ZLM_BIN REDIS_BIN ONVIF_SIM_JAR; do
  [[ -f "${!key:-}" ]] || { echo "Set $key to the corresponding local file" >&2; exit 2; }
done
for t in java ffmpeg python3 curl openssl; do command -v "$t" >/dev/null; done
# Refuse to attach to an existing local service. SO_REUSEADDR permits prior
# TIME_WAIT sockets but not a simultaneously listening benchmark or other server.
python3 - <<'PORTS'
import socket
import sys
for sock_type, ports in (
    (socket.SOCK_STREAM, (21000, 21935, 25060, 26379, 28000, 28082, 28181, 28554, 48091, 48092, 48093, 48094)),
    (socket.SOCK_DGRAM, (21000, 25060, 28000)),
):
    for port in ports:
        with socket.socket(socket.AF_INET, sock_type) as service:
            if sock_type == socket.SOCK_STREAM:
                service.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
            try:
                service.bind(("127.0.0.1", port))
            except OSError:
                sys.exit(f"Refusing to benchmark with reserved loopback port {port} in use")
PORTS
umask 077
run=$(mktemp -d)
export BENCH_RUN="$run" BENCH_HTTP_PORT=28181 BENCH_ZLM_PORT=28082 BENCH_RTSP_PORT=28554
export BENCH_ZLM_SECRET
BENCH_ZLM_SECRET="$(openssl rand -hex 18)"
export GB_TALK_FIXTURE_PASSWORD GB_TALK_EVENTS
GB_TALK_FIXTURE_PASSWORD="$(openssl rand -hex 18)"
GB_TALK_EVENTS="$run/talk-device.jsonl"
export VOG_JWT_SECRET
VOG_JWT_SECRET="$(openssl rand -hex 32)"
export NO_PROXY=127.0.0.1,localhost no_proxy=127.0.0.1,localhost TZ=UTC
export BENCH_GIT_SHA
BENCH_GIT_SHA="$(git rev-parse HEAD)"
export OPENBLAS_NUM_THREADS=1 OMP_NUM_THREADS=1
printf 'Evidence directory: %s\n' "$run"
pids=()
cleanup() { kill "${pids[@]}" 2>/dev/null || true; wait "${pids[@]}" 2>/dev/null || true; }
trap cleanup EXIT
"$REDIS_BIN" --bind 127.0.0.1 --port 26379 --save '' --appendonly no --dir "$run" >"$run/redis.log" 2>&1 &
pids+=("$!"); export BENCH_REDIS_PID="$!"
sed -e "s/^secret=.*/secret=$BENCH_ZLM_SECRET/" -e 's/18181/28181/g' -e 's/18082/28082/g' \
  -e 's/18554/28554/g' -e 's/11935/21935/g' -e 's/18000/28000/g' -e 's/port=11000/port=21000/' \
  -e '/^\[general\]/a listen_ip=127.0.0.1' scripts/lab-e2e/zlm.ini >"$run/zlm.ini"
printf "\n[srt]\nport=0\n" >>"$run/zlm.ini"
# ZLM is a synthetic fixture only. Use a private working directory and no affinity.
(cd "$run" && exec "$ZLM_BIN" -c "$run/zlm.ini" -t 2 --affinity=0) >"$run/zlm.log" 2>&1 &
pids+=("$!"); export BENCH_ZLM_PID="$!"
mkdir "$run/home" "$run/recordings"
java -Duser.home="$run/home" -jar "$VOG_JAR" --spring.profiles.active=dev,repo,inte,lab \
  --server.address=127.0.0.1 --server.port="$BENCH_HTTP_PORT" \
  --spring.data.redis.host=127.0.0.1 --spring.data.redis.port=26379 \
  "--spring.datasource.dynamic.datasource.master.url=jdbc:sqlite:$run/vog.db?journal_mode=WAL&busy_timeout=5000" \
  --local.sip.server.port=25060 --local.sip.server.listen-ip=127.0.0.1 --local.sip.client.enabled=false \
  --local.sip.server.password="$GB_TALK_FIXTURE_PASSWORD" \
  --voglander.gb-talk.channels=34020000001320000091/34020000001320000092 \
  --voglander.gb-talk.bind-ip=127.0.0.1 --voglander.gb-talk.media-ip=127.0.0.1 \
  --local.zlm.host=127.0.0.1 --local.zlm.port="$BENCH_ZLM_PORT" --local.zlm.server-id=zlm-product \
  --local.zlm.secret="$BENCH_ZLM_SECRET" \
  --voglander.protocol-lab.enabled=false --voglander.protocol-lab.push.auto=false \
  --voglander.onvif.allowed-subnets=127.0.0.1/32 \
  --voglander.cloud-recordings.enabled=true "--voglander.cloud-recordings.path=$run/recordings" \
  >"$run/voglander.log" 2>&1 &
pids+=("$!"); export BENCH_VOG_PID="$!"
ready=0
for _ in {1..75}; do
  if curl --noproxy '*' -fsS --max-time 1 "http://127.0.0.1:$BENCH_HTTP_PORT/lab-e2e/index.html" >/dev/null 2>&1 &&
      curl --noproxy '*' -sS --max-time 1 "http://127.0.0.1:$BENCH_ZLM_PORT/" >/dev/null 2>&1; then
    ready=1; break
  fi
  kill -0 "$BENCH_VOG_PID" "$BENCH_ZLM_PID" || exit 1
  sleep 1
done
[[ "$ready" == 1 ]]
for n in {1..4}; do
  # Four independent synthetic encoders and four ONVIF services; no visual/identifying footage.
  ffmpeg -nostdin -v error -re -f lavfi -i "testsrc2=size=320x180:rate=15,hue=h=$((n*50))" \
    -c:v libx264 -threads 1 -g 15 -bf 0 -profile:v baseline -pix_fmt yuv420p -tune zerolatency -f flv \
    "rtmp://127.0.0.1:21935/live/media-bench-$n" >"$run/encoder-$n.log" 2>&1 &
  pids+=("$!")
  java -Xms24m -Xmx64m -XX:ActiveProcessorCount=2 -jar "$ONVIF_SIM_JAR" --bind 127.0.0.1 \
    --http-port "4809$n" --discovery-port 0 --name "Media benchmark fixture $n" \
    --main-rtsp "rtsp://127.0.0.1:$BENCH_RTSP_PORT/live/media-bench-$n" \
    --sub-rtsp "rtsp://127.0.0.1:$BENCH_RTSP_PORT/live/media-bench-$n" >"$run/camera-$n.log" 2>&1 &
  pids+=("$!")
done
python3 scripts/gb-talk/device.py --duration 900 --platform-port 25060 >"$GB_TALK_EVENTS" 2>"$run/talk-device.log" &
pids+=("$!")
python3 scripts/media-bench/flv_load.py "$@"
