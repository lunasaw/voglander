#!/usr/bin/env bash
set -Eeuo pipefail
repo="$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")/../.." && pwd)"
cd "$repo"
jar="${VOG_JAR:-$repo/voglander-web/target/voglander.jar}"
exec java -Duser.home="${VOG_HOME:-/tmp/voglander-lab-home}" -jar "$jar" --spring.profiles.active=dev,repo,inte,lab \
  --server.address="${VOG_BIND:-127.0.0.1}" --server.port=18181 \
  --spring.data.redis.host=127.0.0.1 --spring.data.redis.port=16379 \
  "--spring.datasource.dynamic.datasource.master.url=jdbc:sqlite:${VOG_DB:-/tmp/voglander-lab.db}?journal_mode=WAL&busy_timeout=5000" \
  --local.sip.client.clientId=34020000001320000011 --local.sip.client.domain=127.0.0.1 \
  --local.sip.client.listen-ip=127.0.0.1 --local.sip.server.listen-ip=127.0.0.1 \
  --local.zlm.host=127.0.0.1 --local.zlm.port=18082 --local.zlm.server-id=zlm-lab \
  --local.zlm.secret=voglander-local-lab \
  --voglander.protocol-lab.push.zlm-mode=true --voglander.protocol-lab.push.zlm-secret=voglander-local-lab \
  --voglander.protocol-lab.push.zlm-host=http://127.0.0.1:18082 --voglander.protocol-lab.push.zlm-rtmp-port=11935 \
  --voglander.protocol-lab.push.auto="${LAB_AUTO_PUSH:-true}" --voglander.protocol-lab.push.transcode=false \
  --voglander.protocol-lab.push.allowed-root="${VOG_MEDIA_ROOT:-$repo/voglander-web/src/main/resources/files}" \
  --voglander.protocol-lab.push.media-file="${VOG_MEDIA_FILE:-$repo/voglander-web/src/main/resources/files/invite.mp4}" "$@"
