#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")"
umask 077
name=${1:?}; [[ "$name" =~ ^v4gb-[a-z0-9]{3,20}$ ]]
jar="$VGL_JAR"
[[ "$(shasum -a 256 "$jar" | cut -d' ' -f1)" == "$VGL_SHA" ]]
docker run --pull never -d --rm --network none --tmpfs /data:rw,noexec,nosuid,size=16m --name "$name-redis" redis:7.2.11-alpine redis-server --save "" --appendonly no >/dev/null
trap 'docker rm -f "$name" "$name-peer" "$name-redis" >/dev/null 2>&1 || true' ERR
docker run --pull never -d --rm --network "container:$name-redis" --name "$name-peer" -v "$PWD/peer.py:/peer.py:ro" python:3.12-alpine python -u /peer.py >/dev/null
docker run --pull never -d --name "$name" --network "container:$name-redis" \
  --cpus 2 --memory=950m -v "$jar:/candidate.jar:ro" -v "$PWD/media-peer:/media-peer:ro" -w /runtime \
  -e TOKEN_SECRET="$(openssl rand -hex 40)" -e VOG_JWT_SECRET="$(openssl rand -hex 32)" -e VOGLANDER_BOOTSTRAP_ADMIN_PASSWORD \
  maven:3.9.11-eclipse-temurin-17 sh -ec 'cp /candidate.jar /runtime/fixture.jar && exec "$@"' _ java -Duser.home=/runtime/home -XX:TieredStopAtLevel=1 -Xmx630m -XX:ActiveProcessorCount=2 -jar /runtime/fixture.jar   \
  --server.port=19091 --logging.level.root=WARN --local.sip.client.ip=127.0.0.1 --local.sip.client.domain=127.0.0.1   \
  --local.sip.server.ip=127.0.0.1 --voglander.protocol-lab.push.auto=false --voglander.vision-plugins.enabled=false   \
  --voglander.onvif.discovery-enabled=false --voglander.protocol-lab.enabled=true --sip.client.enabled=true   \
  --voglander.protocol-lab.managed-local=false --voglander.protocol-lab.push.ffmpeg-path=/media-peer   \
  --voglander.protocol-lab.push.media-file=/media-peer --voglander.protocol-lab.push.zlm-mode=false   \
  --voglander.gb-talk.channels=34020000001320000991/34020000001320000992   \
  --voglander.gb-talk.media-ip=127.0.0.1 --voglander.gb-talk.bind-ip=127.0.0.1   \
  --local.gateway.node-id=node-lab --gateway.gb28181.store.type=redis --gateway.nodes.other=http://127.0.0.1:19192   \
  --local.zlm.server-id=qa-media --local.zlm.host=127.0.0.1 --local.zlm.port=19192 > /dev/null
bash ready.sh "$name"
docker exec "$name-redis" redis-cli -n 1 set sip:invite:ctx:v4gb-invite-1 '{"nodeId":"other","ctxKey":"synthetic-ctx"}' EX 900 | grep -q OK
