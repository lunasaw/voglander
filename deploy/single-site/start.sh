#!/usr/bin/env bash
set -Eeuo pipefail
: "${VOG_JWT_SECRET:?}" "${VOG_ZLM_SECRET:?}" "${VOG_ADMIN_PASSWORD:?}" "${VOG_MEDIA_IP:?}"
(( ${#VOG_JWT_SECRET} >= 32 && ${#VOG_ZLM_SECRET} >= 32 && ${#VOG_ADMIN_PASSWORD} >= 16 )) || {
  echo "JWT/ZLM 密钥各至少 32 字符；管理员密码至少 16 字符" >&2; exit 2;
}
data=${VOG_DATA_DIR:-/data}
jar=${VOG_JAR_PATH:-/opt/voglander/voglander.jar}
# A deferred SQLite transaction can fail when upgrading a stale read snapshot to a writer.
# Serialize writer admission at BEGIN; retain the previous mode as an operational rollback.
sqlite_tx_mode=${VOG_SQLITE_TRANSACTION_MODE:-IMMEDIATE}
case "$sqlite_tx_mode" in
  IMMEDIATE|DEFERRED) ;;
  *) echo 'VOG_SQLITE_TRANSACTION_MODE must be IMMEDIATE or DEFERRED' >&2; exit 2 ;;
esac
args=(
  "--voglander.cloud-recordings.enabled=${VOG_CLOUD_RECORDINGS_ENABLED:-false}"
  "--voglander.cloud-recordings.path=${VOG_CLOUD_RECORDINGS_PATH:-/recordings}"
  "--voglander.vision.onvif-person-enabled=${VOG_VISION_ONVIF_PERSON_ENABLED:-false}"
  --spring.profiles.active=prod,repo,inte --server.port=18181
  --spring.data.redis.host=127.0.0.1 --spring.data.redis.port=16379
  --local.gateway.gb28181.store.type=memory
  "--spring.datasource.dynamic.datasource.master.url=jdbc:sqlite:$data/app.db?journal_mode=WAL&busy_timeout=5000&transaction_mode=$sqlite_tx_mode"
  --local.sip.enable=true --local.sip.enable-log=false --local.sip.server.enabled=true
  "--local.sip.server.ip=${VOG_MEDIA_IP}" --local.sip.client.enabled=false
  --local.zlm.host=127.0.0.1 --local.zlm.port=18082 --local.zlm.server-id=zlm-product
  "--voglander.media.sdp-ip=${VOG_MEDIA_IP}"
  --live.reuse-verify-enabled=true
  "--voglander.bootstrap.stock-media-cluster=${VOG_BOOTSTRAP_STOCK_MEDIA_CLUSTER:-false}"
  "--voglander.bootstrap.offline-device-examples=${VOG_BOOTSTRAP_OFFLINE_DEVICE_EXAMPLES:-true}"
  --voglander.bootstrap.local-media=true --springdoc.api-docs.enabled=false --springdoc.swagger-ui.enabled=false
  --logging.level.javax.sip=INFO --logging.level.io.github.lunasaw.gbproxy=INFO
)
if [[ ${VOG_DEVICE_MAP_ENABLED:-false} == true ]]; then
  args+=(--voglander.device-map.enabled=true
    "--voglander.device-map.amap-web-key=${VOG_AMAP_JS_KEY:-}"
    '--voglander.device-map.amap-security-code=${VOG_AMAP_JS_SECRET:}'
    "--voglander.device-map.coordinate-system=${VOG_DEVICE_MAP_DATUM:-UNKNOWN}"
    "--voglander.device-map.evidence-bindings=${VOG_DEVICE_MAP_BINDINGS:-}")
fi
if [[ ${VOG_VISION_TASK_FIXTURES:-false} == true ]]; then
  args+=(--voglander.vision.fixture-tasks-enabled=true --voglander.task.runtime-enabled=true
    "--voglander.vision.fixture-bindings=${VOG_VISION_FIXTURE_BINDINGS:-}")
fi
if [[ ${VOG_FACE_ROUTE_ENABLED:-false} == true ]]; then
  args+=(--voglander.vision.face-route.enabled=true)
fi
# Bind secrets via environment, not the process argument list.
exec java "-Duser.home=$data" -jar "$jar" \
  '--voglander.bootstrap.admin-password=${VOG_ADMIN_PASSWORD}' \
  '--local.zlm.secret=${VOG_ZLM_SECRET}' "${args[@]}"
