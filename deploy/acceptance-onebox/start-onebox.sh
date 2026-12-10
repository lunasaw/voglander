#!/bin/bash
set -euo pipefail
umask 077
cd /opt/onebox/run
export TZ=UTC VOG_MEDIA_IP=127.0.0.1 VOG_ZLM_STOCK_KEEPALIVE=true VOG_BOOTSTRAP_STOCK_MEDIA_CLUSTER=false VOG_BOOTSTRAP_OFFLINE_DEVICE_EXAMPLES=false
export VOG_DATA_DIR=/data VOG_CLOUD_RECORDINGS_PATH=/recordings VOG_CLOUD_RECORDINGS_ENABLED=false
export LOCAL_SIP_SERVER_LISTEN_IP=127.0.0.1 VOG_MANAGED_PROTOCOL_LAB=true VOG_SIMULATOR=false
rand() { tr -d '\n-' </proc/sys/kernel/random/uuid; tr -d '\n-' </proc/sys/kernel/random/uuid; }
export VOG_JWT_SECRET="${VOG_JWT_SECRET:-$(rand)}" VOG_ZLM_SECRET="${VOG_ZLM_SECRET:-$(rand)}" VOG_ADMIN_PASSWORD="${VOG_ADMIN_PASSWORD:-$(rand)}"
export LOCAL_SIP_SERVER_PASSWORD="${LOCAL_SIP_SERVER_PASSWORD:-$(rand)}"
mkdir -p /data/redis /recordings /run/simulator
printf '%s' "$LOCAL_SIP_SERVER_PASSWORD" >/opt/onebox/run/sip.password
export DS_STATE_DIR=/run/simulator DS_HTTP_PORT=28090 DS_GB_LAB_PORT=5060 DS_GB_PLAYBACK_ENABLED=true DS_GB_PLAYBACK_RTP_SOURCE_PORT=30998 DS_GB_PLAYBACK_RTP_RECEIVER_RANGE=31000-31063
export DEVICE_SIMULATOR_SIP_SERVER_ID=34020000002000000001 DEVICE_SIMULATOR_SIP_PASSWORD_FILE=/opt/onebox/run/sip.password
# Bound the JVMs separately; one container does not mean shared heap.
pids=()
cleanup() { if (("${#pids[@]}")); then kill -TERM "${pids[@]}" 2>/dev/null || true; wait "${pids[@]}" 2>/dev/null || true; fi; }
trap 'exit 0' TERM INT
trap cleanup EXIT
port_ready() { for ((i=0;i<90;i++)); do (echo >/dev/tcp/127.0.0.1/"$1") 2>/dev/null && return 0; sleep 1; done; return 1; }
/opt/onebox/redis/lib/ld-musl-aarch64.so.1 --library-path /opt/onebox/redis/lib /opt/onebox/redis/redis-server --bind 127.0.0.1 --port 16379 --dir /data/redis --save '' & pids+=($!)
port_ready 16379
echo 'ready redis'
( cd /opt/media/bin; exec /bin/sh /product/zlm-entrypoint.sh ) & pids+=($!)
port_ready 18082
echo 'ready zlm'
( export JAVA_TOOL_OPTIONS="-Xms96m -Xmx640m"; cd /data; exec /bin/bash /opt/voglander/start.sh ) & pids+=($!)
for ((i=0;i<100;i++)); do if curl --max-time 2 -fsS http://127.0.0.1:18181/api/v1/health >/dev/null 2>&1; then break; fi; sleep 1; done
curl --max-time 2 -fsS http://127.0.0.1:18181/api/v1/health >/dev/null
echo 'ready backend'
( cd /run/simulator; exec java -Xms48m -Xmx256m -cp '/app/classes:/app/lib/*' io.github.lunasaw.devicesimulator.web.Main ) & pids+=($!)
port_ready 28090
echo 'ready simulator'
/opt/onebox/nginx/lib/ld-musl-aarch64.so.1 --library-path /opt/onebox/nginx/lib /opt/onebox/nginx/nginx -c /opt/onebox/nginx.conf -g 'daemon off;' & pids+=($!)
port_ready 8080
echo 'ready frontend'
wait -n "${pids[@]}"
echo 'onebox supervised service exited'
exit 11
