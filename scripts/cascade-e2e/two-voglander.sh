#!/usr/bin/env bash
set -Eeuo pipefail
here=$(cd "$(dirname "$0")" && pwd)
cd "$here/../.."
: "${VOG_JAR:=$PWD/voglander-web/target/voglander.jar}"
: "${ZLM_BIN:?absolute MediaServer executable}"
: "${ONVIF_SERVER_JAR:?absolute Onvif-Proxy 0.1.2 executable jar}"
: "${REDIS_BIN:=$(command -v redis-server)}"
reports=${CASCADE_REPORT_DIR:-${TMPDIR:-/tmp}}
mkdir -p "$reports"; run=$(mktemp -d "$reports/two-voglander.XXXXXX")
mkdir -p "$run"/{upper,lower}/home
export CASCADE_RUN="$run" CASCADE_TEST_PASSWORD="$(openssl rand -hex 15)" NO_PROXY=127.0.0.1,localhost no_proxy=127.0.0.1,localhost
pids=()
upper_pid=
cleanup() {
  if [[ -n $upper_pid ]]; then kill -CONT "$upper_pid" 2>/dev/null || true; fi
  if (( ${#pids[@]} )); then
    kill "${pids[@]}" 2>/dev/null || true
    wait "${pids[@]}" 2>/dev/null || true
  fi
}
trap cleanup EXIT
echo "Evidence: $run"
sed -e 's/18181/19181/g; s/18082/19082/g; s/11935/12935/g; s/18000/19000/g; s/18554/19554/g; s/11000/12000/g; s/31000-31063/32000-32063/g; s/zlm-lab/zlm-upper/g; s#^allow_origins=.*#allow_origins=http://127.0.0.1:19181,http://127.0.0.1:19183#' scripts/lab-e2e/zlm.ini >"$run/upper/zlm.ini"
printf '\n[srt]\nport=19010\n' >>"$run/upper/zlm.ini"
cp scripts/lab-e2e/zlm.ini "$run/lower/zlm.ini"
for lane in upper lower; do
  port=16379
  [[ "$lane" == lower ]] || port=17379
  "$REDIS_BIN" --bind 127.0.0.1 --port "$port" --save '' --appendonly no --dir "$run/$lane" >"$run/$lane/redis.log" 2>&1 & pids+=("$!")
  "$ZLM_BIN" -c "$run/$lane/zlm.ini" -t 2 --affinity=0 >"$run/$lane/media.log" 2>&1 & pids+=("$!")
  if [[ "$lane" == lower ]]; then export CASCADE_EAST_ZLM_PID="$!"; fi
done
if [[ ${CASCADE_REGIONAL_VERIFY:-false} == true ]]; then
  mkdir -p "$run/west"
  sed -e 's/18082/20082/g; s/11935/21935/g; s/18000/20000/g; s/18554/20554/g; s/11000/21000/g; s/31000-31063/33000-33063/g; s/zlm-lab/zlm-west/g'     scripts/lab-e2e/zlm.ini >"$run/west/zlm.ini"
  printf '\n[srt]\nport=20010\n' >>"$run/west/zlm.ini"
  "$ZLM_BIN" -c "$run/west/zlm.ini" -t 2 --affinity=0 >"$run/west/media.log" 2>&1 & pids+=("$!")
fi
export CASCADE_UPPER_SIP_IP=127.0.0.1 CASCADE_LOWER_SIP_IP=127.0.0.1
route_options=()
if [[ ${CASCADE_SPLIT_NETWORK_VERIFY:-false} == true ]]; then
  # Distinct addresses in this isolated Linux loopback, not a routed/NAT production test.
  export CASCADE_UPPER_SIP_IP=127.51.0.2 CASCADE_LOWER_SIP_IP=127.52.0.2
  route_options=('--gateway.cascade.adapted-rtp-destinations[34020000002000000099]=127.0.0.1')
fi
start_vog() {
  local lane=$1 http=$2 redis=$3 sip=$4 node=$5 media=$6 address=$7
  shift 7
  VOG_JWT_SECRET="$(openssl rand -hex 32)" java -Duser.home="$run/$lane/home" -jar "$VOG_JAR" \
    --spring.profiles.active=dev,repo,inte,lab --server.address=127.0.0.1 --server.port="$http" \
    --spring.data.redis.host=127.0.0.1 --spring.data.redis.port="$redis" \
    "--spring.datasource.dynamic.datasource.master.url=jdbc:sqlite:$run/$lane/vog.db?journal_mode=WAL&busy_timeout=5000" \
    --local.sip.server.ip="$address" --local.sip.server.listen-ip="$address" --local.sip.server.port="$sip" \
    --local.sip.client.ip="$address" --local.sip.client.domain="$address" --local.sip.client.listen-ip="$address" \
    --local.gateway.node-id="cascade-$lane" --local.zlm.host=127.0.0.1 --local.zlm.port="$media" \
    --local.zlm.server-id="$node" --local.zlm.secret=voglander-local-lab \
    --voglander.protocol-lab.enabled=false "$@" >"$run/$lane/application.log" 2>&1 &
  pids+=("$!")
}
start_vog upper 19181 17379 25060 zlm-upper 19082 "$CASCADE_UPPER_SIP_IP" --voglander.media.sdp-ip=127.0.0.1 --local.sip.server.password="$CASCADE_TEST_PASSWORD" \
  --local.sip.server.serverId=34020000002000000099 --local.sip.server.domain=34020000002000000099 --local.sip.client.enabled=false --local.sip.client.port=26061 --local.sip.client.clientId=34020000002000000199
upper_pid="${pids[-1]}"
export CASCADE_UPPER_PID="$upper_pid"
archive_options=()
camera_options=()
if [[ ${CASCADE_PROFILEG_VERIFY:-false} == true ]]; then
  : "${CASCADE_PROFILEG_WORKER:?profile-g archive worker path}"
  : "${CASCADE_PROFILEG_CAMERA:?strict profile-g RTSP stub path}"
  archive_options=(--voglander.onvif.cascade-archive.enabled=true --voglander.onvif.cascade-archive.worker="$CASCADE_PROFILEG_WORKER"
    --voglander.onvif.cascade-archive.local-rtmp-port=11935)
  if [[ ${CASCADE_PROFILEG_CONTROL_ENABLED:-false} == true ]]; then
    archive_options+=(--voglander.onvif.cascade-archive.control-enabled=true)
  fi
  camera_options=(--replay-rtsp rtsp://127.0.0.1:38554/archive/ --archive-start 2026-06-01T08:00:00Z --archive-end 2026-06-01T08:10:00Z)
  for spec in a:red b:blue seek:lime; do
    IFS=: read -r name color <<<"$spec"
    ffmpeg -nostdin -loglevel error -f lavfi -i "color=$color:s=160x96:r=10" -frames:v 1 -threads 1 \
      -c:v libx264 -tune zerolatency -profile:v baseline -g 1 -f h264 "$run/lower/$name.h264"
  done
  PROFILE_G_CLIP_A="$run/lower/a.h264" PROFILE_G_CLIP_B="$run/lower/b.h264" PROFILE_G_CLIP_SEEK="$run/lower/seek.h264" PROFILE_G_FRAMES=60 \
    PROFILE_G_CONTROLS="${CASCADE_PROFILEG_CONTROL_VERIFY:-false}" python3 "$CASCADE_PROFILEG_CAMERA" >"$run/lower/profileg-wire.jsonl" 2>"$run/lower/profileg-stub.err" & pids+=("$!")
fi
recovery_options=()
if [[ ${CASCADE_RECOVERY_VERIFY:-false} == true ]]; then
  recovery_options=(--gateway.cascade.register-timeout-sec=8)
fi
start_vog lower 18181 16379 5060 zlm-lab 18082 "$CASCADE_LOWER_SIP_IP" --local.sip.client.enabled=true \
  --local.sip.server.password="$CASCADE_TEST_PASSWORD" --local.sip.client.port=5061 --local.sip.client.clientId=34020000002000000098 --voglander.onvif.allowed-subnets=127.0.0.1/32 "${archive_options[@]}" "${recovery_options[@]}" "${route_options[@]}"
for port in 18181 19181; do
  for i in {1..55}; do
    if curl -fsS --max-time 1 "http://127.0.0.1:$port/lab-e2e/index.html" >/dev/null 2>&1; then break; fi
    sleep 1
  done
  curl -fsS --max-time 2 "http://127.0.0.1:$port/lab-e2e/index.html" >/dev/null
done
fixture_publish=11935
fixture_rtsp=18554
export CASCADE_FIXTURE_MEDIA_PORT=18082
if [[ ${CASCADE_REGIONAL_HEALTH_VERIFY:-false} == true ]]; then
  fixture_publish=12935; fixture_rtsp=19554; export CASCADE_FIXTURE_MEDIA_PORT=19082
fi
ffmpeg -nostdin -v error -re -f lavfi -i testsrc2=size=320x180:rate=15 -c:v libx264 -threads 1 -g 15 -bf 0 -profile:v baseline -pix_fmt yuv420p -tune zerolatency -f flv rtmp://127.0.0.1:"$fixture_publish"/live/onvif-fixture >"$run/lower/fixture-video.log" 2>&1 & pids+=("$!")
java -jar "$ONVIF_SERVER_JAR" --bind 127.0.0.1 --http-port 38093 --discovery-port 0 --name "Cascade fixture" --main-rtsp rtsp://127.0.0.1:"$fixture_rtsp"/live/onvif-fixture --sub-rtsp rtsp://127.0.0.1:"$fixture_rtsp"/live/onvif-fixture "${camera_options[@]}" >"$run/lower/fixture-camera.log" 2>&1 & pids+=("$!")
if [[ ${CASCADE_REGIONAL_VERIFY:-false} == true ]]; then
  CASCADE_NATIVE_FIXTURE="$here/native-camera.py"
  ffmpeg -nostdin -v error -re -f lavfi -i "testsrc2=size=320x180:rate=15,negate" -c:v libx264 -threads 1 -g 15 -bf 0 \
    -profile:v baseline -pix_fmt yuv420p -tune zerolatency -f flv rtmp://127.0.0.1:11935/live/talk_fixture_video \
    >"$run/lower/native-fixture-video.log" 2>&1 & pids+=("$!")
fi
if [[ ${CASCADE_VALIDATE_ARCHIVE_WINDOW:-false} == true ]]; then
  export CASCADE_NATIVE_FIXTURE="$here/native-camera.py"
  for color in red blue; do
    ffmpeg -nostdin -v error -re -f lavfi -i "color=c=$color:size=320x180:rate=15" -c:v libx264 \
      -threads 1 -g 15 -bf 0 -profile:v baseline -pix_fmt yuv420p -tune zerolatency -f flv \
      "rtmp://127.0.0.1:11935/live/archive_$color" >"$run/lower/native-archive-$color.log" 2>&1 & pids+=("$!")
  done
fi
if [[ "${CASCADE_NATIVE_FIXTURE:-}" != "" ]]; then
  native_options=()
  [[ ${CASCADE_REGIONAL_VERIFY:-false} != true && ${CASCADE_VALIDATE_ARCHIVE_WINDOW:-false} != true ]] || native_options=(--zlm-port 18082 --platform-host "$CASCADE_LOWER_SIP_IP")
  GB_TALK_ZLM_SECRET=voglander-local-lab GB_TALK_FIXTURE_PASSWORD="$CASCADE_TEST_PASSWORD" python3 "$CASCADE_NATIVE_FIXTURE" \
    --device 34020000001320000091 --channel 34020000001320000092 --platform 34020000002000000001 \
    --platform-port 5060 --duration 220 --verify-ptz "${native_options[@]}" >"$run/lower/gb-camera.jsonl" 2>&1 & pids+=("$!")
fi
python3 "$here/two_voglander.py" | tee "$run/result.jsonl"
if [[ -n ${VOG_FRONTEND_DIST:-} && -n ${VOG_PLAYWRIGHT:-} && -n ${CHROME:-} ]]; then
  node "$here/two-voglander-browser.mjs"
fi
