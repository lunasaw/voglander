#!/usr/bin/env bash
set -euo pipefail
umask 077
kit=$(cd "$(dirname "$0")" && pwd)
jar="$(cd "$(dirname "${VGL_JAR:?set VGL_JAR}")" && pwd)/$(basename "$VGL_JAR")"
newman="$(cd "${VGL_NEWMAN:?set VGL_NEWMAN to the node_modules directory}" && pwd)"
digest=${VGL_SHA:?missing artifact digest}
test "$(shasum -a 256 "$jar" | cut -d' ' -f1)" = "$digest"
test -e "$newman/.bin/newman"
id=bs-map-$(openssl rand -hex 6)
out=${1:-"$kit/$id"}
mkdir -m 700 "$out"
cd "$out"
reporter="$kit/summarize.cjs"
if [[ ${VOG_APIFOX_CAPTURE_SHAPES:-0} = 1 ]]; then
  reporter="$PWD/observe.cjs"
  python3 -B "$kit/../runner/observe.py" map "$reporter"
fi
echo "Evidence: $PWD"
mkdir -m 700 tls node_modules
echo "$digest" > artifact.sha256
cp "$kit/scenarios.json" .
node "$kit/compile.cjs" scenarios.json
cmp collection.json "$kit/collection.json"
docker_python=python:3.12-alpine
docker_java=maven:3.9.11-eclipse-temurin-17
docker_node=${VGL_NODE:-node:24-bookworm-slim}
docker_redis=redis:7.2.11-alpine
for image in "$docker_python" "$docker_java" "$docker_node" "$docker_redis";do
 docker image inspect -f '{{.Id}}' "$image" >> image-digests.txt
done
export QA_PASSWORD="Qa_$(openssl rand -hex 12)X!"
export MAP_MEMBER="Qa_$(openssl rand -hex 6)X!"
export MAP_A=$(openssl rand -hex 16)
export MAP_B=$(openssl rand -hex 16)
export MAP_ROUTE=$(openssl rand -hex 16)
export ISOLATION_TAG="$id"
export VOG_JWT_SECRET=$(openssl rand -hex 32)
export TOKEN_SECRET=$(openssl rand -hex 40)
export VOGLANDER_BOOTSTRAP_ADMIN_PASSWORD=$QA_PASSWORD
export TRUSTPASS=$(openssl rand -hex 14)
cleanup(){
 rc=$?
 trap - EXIT
 for name in "$id-run" "$id" "$id-upstream" "$id-redis"; do
  if [[ "$(docker inspect -f '{{index .Config.Labels "qa.map.owner"}}' "$name" 2>/dev/null || true)" = "$id" ]]; then
   docker rm -fv "$name" >/dev/null || rc=1
  fi
 done
 python3 -B -c 'from pathlib import Path;Path("tls/key.pem").unlink(missing_ok=True);Path("tls/cert.pem").unlink(missing_ok=True);Path("tls").rmdir()'
 if test -f volume.id && docker volume inspect "$(cat volume.id)" >/dev/null 2>&1; then
   echo "Temporary driver volume remains" >&2
   rc=1
 else
   echo 'temporaryContainersRemoved=true temporaryVolumeRemoved=true temporaryTLSPairRemoved=true' > resources.txt
 fi
 exit "$rc"
}
trap cleanup EXIT
openssl req -x509 -newkey rsa:2048 -sha256 -nodes -days 1 -subj '/CN=temporary-map-fixture' -addext 'subjectAltName=DNS:restapi.amap.com,DNS:webapi.amap.com' -addext 'basicConstraints=critical,CA:FALSE' -addext 'extendedKeyUsage=serverAuth' -keyout tls/key.pem -out tls/cert.pem 2>/dev/null
docker run -d --pull never --network none --label "qa.map.owner=$id" --name "$id-redis" --tmpfs /data:rw,nosuid,noexec,size=32m "$docker_redis" redis-server --save '' --appendonly no >/dev/null
[[ "$(docker inspect -f '{{.HostConfig.NetworkMode}}' "$id-redis")" = none ]]
shared=(--pull never --network "container:$id-redis" --label "qa.map.owner=$id")
docker run -d "${shared[@]}" --name "$id-upstream" --read-only -v "$PWD/tls:/tls:ro" -v "$kit/provider.py:/provider.py:ro" -e MAP_A -e MAP_B "$docker_python" python -B /provider.py >/dev/null
for _ in {1..30}; do
 if docker logs "$id-upstream" 2>/dev/null | grep -qx ready;then break;fi
 sleep 1
done
docker logs "$id-upstream" 2>/dev/null | grep -qx ready
docker run -d "${shared[@]}" --name "$id" --volume /runtime -v "$jar:/candidate.jar:ro" -v "$PWD/tls/cert.pem:/fixture.pem:ro" -w /runtime -e ISOLATION_TAG -e TRUSTPASS -e TOKEN_SECRET -e VOG_JWT_SECRET -e VOGLANDER_BOOTSTRAP_ADMIN_PASSWORD "$docker_java" sh -ec '
  umask 077
  printf "%s" "$ISOLATION_TAG" > /runtime/.projection-only
  cp /candidate.jar /tmp/candidate.jar
  cat /etc/hosts > /tmp/project-hosts
  echo "127.0.0.1 restapi.amap.com webapi.amap.com" >> /tmp/project-hosts
  keytool -importcert -noprompt -alias mock-local-only -file /fixture.pem -keystore /tmp/map-trust.p12 -storetype PKCS12 -storepass:env TRUSTPASS >/dev/null
  exec java -Duser.home=/runtime/home -Duser.timezone=UTC -Djdk.net.hosts.file=/tmp/project-hosts -Djavax.net.ssl.trustStore=/tmp/map-trust.p12 -Djavax.net.ssl.trustStorePassword="$TRUSTPASS" -XX:TieredStopAtLevel=1 -Xmx860m -XX:ActiveProcessorCount=2 -jar /tmp/candidate.jar --server.port=19091 --logging.level.root=WARN --local.sip.client.ip=127.0.0.1 --voglander.protocol-lab.enabled=false --voglander.vision-plugins.enabled=false --voglander.onvif.discovery-enabled=false --voglander.device-map.enabled=true --voglander.device-map.coordinate-system=WGS84 --voglander.device-map.evidence-bindings=camera=34020000001320007801,no_fix=34020000001320007802 --voglander.image.enabled=true --voglander.tianyan.region-catalog-seed-enabled=true --voglander.tianyan.enabled=true --voglander.tianyan.actor-ids=1
' >/dev/null
docker inspect -f '{{range .Mounts}}{{if eq .Destination "/runtime"}}{{.Name}}{{end}}{{end}}' "$id" > volume.id
test -s volume.id
for n in "$id" "$id-upstream"; do
 [[ "$(docker inspect -f '{{.HostConfig.NetworkMode}}' "$n")" = "container:$(docker inspect -f '{{.Id}}' "$id-redis")" ]]
done
for i in {1..260};do
 if [[ "$(docker inspect -f '{{.State.Running}}' "$id")" != true ]]; then
  docker logs "$id" 2>&1 |grep -E 'APPLICATION FAILED|Caused by:|Exception encountered|BeanCreationException'|cut -c1-145|tail -10
  exit 1
 fi
 if [[ $(docker exec "$id" curl -s --max-time 5 -o /dev/null -w '%{http_code}' http://127.0.0.1:19091/business-settings/gb28181-sip || true) == 403 ]];then break;fi
 sleep 1
done
[[ $(docker exec "$id" sha256sum /tmp/candidate.jar | cut -d " " -f1) == "$digest" ]]
docker exec "$id" curl -fsS --max-time 120 http://127.0.0.1:19091/v3/api-docs | python3 -B "$kit/extract.py"
fixture(){
 docker run --rm "${shared[@]}" --volumes-from "$id" -v "$kit/fixtures.py:/fixtures.py:ro" -e ISOLATION_TAG -e MAP_A -e MAP_B -e MAP_ROUTE "$docker_python" python -B /fixtures.py "$1"
}
fixture seed > fixture.json
docker run --rm "${shared[@]}" --name "$id-run" --volumes-from "$id:ro" -v "$PWD/scenarios.json:/work/scenarios.json:ro" -v "$PWD/collection.json:/work/collection.json:ro" -v "$newman:/work/node_modules:ro" -v "$reporter:/summarize.cjs:ro" -w /work --tmpfs /report:rw,noexec,nosuid,size=128m -e QA_PASSWORD -e MAP_MEMBER -e MAP_A -e MAP_B -e MAP_ROUTE "$docker_node" sh -ec '
  rc=0
  node_modules/.bin/newman run collection.json --env-var qaPassword="$QA_PASSWORD" --env-var mapMember="$MAP_MEMBER" --env-var mapSecA="$MAP_A" --env-var mapSecB="$MAP_B" --env-var mapRoute="$MAP_ROUTE" --reporters json --reporter-json-export /report/data.json --timeout-request 25000 --timeout-script 10000 --ignore-redirects >/dev/null 2>&1 || rc=$?
  node /summarize.cjs /report/data.json "$rc"
' > result.json
docker logs "$id-upstream" 2>/dev/null > provider.ndjson
fixture clear > cleanup.json
docker run --rm "${shared[@]}" -v "$kit/after.py:/after.py:ro" -e QA_PASSWORD "$docker_python" python -B /after.py > after.json
python3 -B "$kit/evaluate.py"
