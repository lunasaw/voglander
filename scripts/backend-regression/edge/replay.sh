#!/usr/bin/env bash
set -euo pipefail
umask 077
kit="$(cd "$(dirname "$0")" && pwd)"
jar="$(cd "$(dirname "${VGL_JAR:?set VGL_JAR}")" && pwd)/$(basename "$VGL_JAR")"
newman="$(cd "${VGL_NEWMAN:?set VGL_NEWMAN to node_modules}" && pwd)"
digest=${VGL_SHA:?missing artifact digest}
scenario=ab620247a750717a3b1e5be70b0c24fa9a1b625a62243218f637008606f4725c
test "$(shasum -a256 "$jar" | cut -d' ' -f1)" = "$digest"
test "$(shasum -a256 "$kit/scenarios.json" | cut -d' ' -f1)" = "$scenario"
test "$(node -p 'require(process.argv[1]).version' "$newman/newman/package.json")" = 6.2.3
id=bs-edge-$(openssl rand -hex 8)
out=${1:?choose a new evidence directory}
mkdir -m 700 "$out"
cd "$out"
reporter="$kit/run.cjs"
if [[ ${VOG_APIFOX_CAPTURE_SHAPES:-0} = 1 ]]; then
  reporter="$PWD/observe.cjs"
  python3 -B "$kit/../runner/observe.py" edge "$reporter"
fi
echo "Evidence: $PWD"
printf '%s\n' "$digest" > artifact.sha256
cp "$kit/scenarios.json" .
node "$kit/compile.cjs" scenarios.json
cmp collection.json "$kit/collection.json"
python_image=python:3.12-alpine
java_image=maven:3.9.11-eclipse-temurin-17
node_image=${VGL_NODE:-node:24-bookworm-slim}
redis_image=redis:7.2.11-alpine
for image in "$python_image" "$java_image" "$node_image" "$redis_image"; do
  docker image inspect -f '{{.Id}}' "$image" >> image-digests.txt
done
label="qa.edge.owner=$id"
volume="$id-volume"
test -z "$(docker volume ls -q --filter "name=^$volume$")"
cleanup(){
  rc=$?
  trap - EXIT
  set +e
  for name in "$id-run" "$id-fixture" "$id-app" "$id-guard" "$id-redis"; do
    if [[ "$(docker inspect -f '{{index .Config.Labels "qa.edge.owner"}}' "$name" 2>/dev/null)" = "$id" ]]; then
      docker rm -fv "$name" >/dev/null || rc=1
    fi
  done
  if [[ "$(docker volume inspect -f '{{index .Labels "qa.edge.owner"}}' "$volume" 2>/dev/null)" = "$id" ]]; then
    docker volume rm "$volume" >/dev/null || rc=1
  fi
  left="$(docker ps -aq --filter "label=$label")" || rc=1
  volumes="$(docker volume ls -q --filter "label=$label")" || rc=1
  if [[ -n "$left" || -n "$volumes" ]]; then
    echo 'Temporary resources remain' >&2
    rc=1
  else
    printf '%s\n' 'temporaryContainersRemoved=true temporaryVolumeRemoved=true sharedLoopbackNamespaceRemoved=true' > resources.txt
  fi
  if [[ "$rc" = 0 && -f summary.json && -f resources.txt ]]; then
    printf '%s\n' 'PASS' > status.txt
  else
    printf '%s\n' 'FAIL' > status.txt
    rc=1
  fi
  unset QA_PASSWORD MAP_MEMBER MAP_A ISOLATION_TAG TOKEN_SECRET VOG_JWT_SECRET VOGLANDER_BOOTSTRAP_ADMIN_PASSWORD
  exit "$rc"
}
trap cleanup EXIT
trap 'exit 130' INT TERM
export QA_PASSWORD="Qa_$(openssl rand -hex 12)X!"
export MAP_MEMBER="Qa_$(openssl rand -hex 6)X!"
export MAP_A="$(openssl rand -hex 16)"
export ISOLATION_TAG="$id"
export VOG_JWT_SECRET="$(openssl rand -hex 32)"
export TOKEN_SECRET="$(openssl rand -hex 40)"
export VOGLANDER_BOOTSTRAP_ADMIN_PASSWORD="$QA_PASSWORD"
docker volume create --label "$label" "$volume" > volume.id
test "$(cat volume.id)" = "$volume"
docker run -d --pull never --network none --name "$id-redis" --label "$label" \
  --tmpfs /data:rw,nosuid,noexec,size=32m "$redis_image" redis-server --save '' --appendonly no >/dev/null
test "$(docker inspect -f '{{.HostConfig.NetworkMode}}' "$id-redis")" = none
shared=(--pull never --network "container:$id-redis" --label "$label")
docker run -d "${shared[@]}" --name "$id-guard" --read-only -v "$kit/guard.py:/guard.py:ro" \
  "$python_image" python -B /guard.py >/dev/null
for _ in {1..30}; do
  if docker logs "$id-guard" 2>/dev/null | grep -qx ready; then break; fi
  sleep 1
done
docker logs "$id-guard" 2>/dev/null | grep -qx ready
docker run -d "${shared[@]}" --name "$id-app" --volume "$volume:/runtime" -v "$jar:/candidate.jar:ro" \
  -w /runtime -e ISOLATION_TAG -e TOKEN_SECRET -e VOG_JWT_SECRET -e VOGLANDER_BOOTSTRAP_ADMIN_PASSWORD \
  "$java_image" sh -ec '
    umask 077
    printf "%s" "$ISOLATION_TAG" > .edge-owner
    cp /candidate.jar /tmp/candidate.jar
    cat /etc/hosts > /tmp/edge-hosts
    echo "127.0.0.1 restapi.amap.com webapi.amap.com" >> /tmp/edge-hosts
    exec java -Duser.home=/runtime/home -Djava.awt.headless=true -Duser.timezone=UTC \
      -Djdk.net.hosts.file=/tmp/edge-hosts -XX:TieredStopAtLevel=1 -XX:ActiveProcessorCount=2 \
      -XX:+UseSerialGC -Xmx600m -Xss768k -XX:MaxDirectMemorySize=96m -jar /tmp/candidate.jar \
      --server.port=19091 --logging.level.root=WARN --local.sip.client.ip=127.0.0.1 \
      --voglander.protocol-lab.enabled=false --voglander.vision-plugins.enabled=false \
      --voglander.onvif.discovery-enabled=false --voglander.device-map.enabled=true \
      --voglander.image.enabled=true --voglander.image.storage.local-root=/runtime/objects \
      --voglander.image.storage.worker-node=edge-private
  ' >/dev/null
for n in "$id-app" "$id-guard"; do
  test "$(docker inspect -f '{{.HostConfig.NetworkMode}}' "$n")" = "container:$(docker inspect -f '{{.Id}}' "$id-redis")"
done
printf '%s\n' 'network=none namespace=shared-loopback hostPorts=0 providerGuard=127.0.0.1:443' > isolation.txt
ready=0
for _ in {1..260}; do
  if [[ "$(docker inspect -f '{{.State.Running}}' "$id-app")" != true ]]; then
    echo 'Candidate stopped during startup' >&2
    exit 1
  fi
  if [[ "$(docker exec "$id-app" curl --noproxy '*' -s --max-time 5 -o /dev/null -w '%{http_code}' \
          http://127.0.0.1:19091/business-settings/gb28181-sip || true)" = 403 ]]; then
    ready=1
    break
  fi
  sleep 1
done
test "$ready" = 1
test "$(docker exec "$id-app" sha256sum /tmp/candidate.jar | cut -d' ' -f1)" = "$digest"
echo 'Isolated candidate ready. Executable digest confirmed.'
docker exec "$id-app" curl --noproxy '*' -fsS --max-time 120 http://127.0.0.1:19091/v3/api-docs | python3 -B "$kit/extract.py"
fixture(){
  docker run --rm "${shared[@]}" --name "$id-fixture" --read-only --volume "$volume:/runtime" \
    -v "$kit/fixtures.py:/fixtures.py:ro" -e ISOLATION_TAG -e MAP_A -e QA_PASSWORD "$python_image" python -B /fixtures.py "$1"
}
fixture seed > fixture.json
echo 'Fixture primary keys, image data and metadata recorded.'
docker run --rm "${shared[@]}" --name "$id-run" --read-only --volume "$volume:/runtime:ro" \
  -v "$PWD/scenarios.json:/work/scenarios.json:ro" -v "$PWD/collection.json:/work/collection.json:ro" \
  -v "$newman:/work/node_modules:ro" -v "$reporter:/work/run.cjs:ro" -w /work \
  --tmpfs /tmp:rw,nosuid,noexec,size=32m -e QA_PASSWORD -e MAP_MEMBER -e MAP_A \
  "$node_image" node run.cjs > result.json
echo 'Newman completed. Verifying persisted state and clearing synthetic data.'
fixture clear > cleanup.json
fixture after > after.json
test "$(docker inspect -f '{{.State.Running}}' "$id-guard")" = true
docker logs "$id-guard" 2>/dev/null > provider.txt
python3 -B "$kit/evaluate.py"
