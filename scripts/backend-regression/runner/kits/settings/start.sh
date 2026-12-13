#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")"
name=${1:?}; kind=${2:-main}
[[ $name == bs-* ]] || { echo 'name must start with bs-';exit 1; }
jar="$VGL_JAR"
test "$(shasum -a 256 "$jar" |cut -d' ' -f1)" = "$VGL_SHA"
extra=(--voglander.protocol-lab.enabled=false); env=(-e LANG=C.UTF-8)
if [[ "$kind" = main ]];then
  env=(-e VOG_JWT_SECRET="$(openssl rand -hex 32)")
  extra=(--voglander.onvif.allowed-subnets=10.77.0.0/24 --voglander.protocol-lab.enabled=true --sip.client.enabled=true --voglander.protocol-lab.managed-local=false)
elif [[ "$kind" != negative ]];then exit 2;fi
docker run --pull never -d --rm --network none --name "$name-redis" --tmpfs /data:rw,nosuid,noexec,size=32m redis:7.2.11-alpine redis-server --save "" --appendonly no >/dev/null
trap 'docker rm -f "$name" "$name-redis" >/dev/null 2>&1 || true' ERR
docker run --pull never -d --name "$name" --network "container:$name-redis" -v "$jar:/candidate.jar:ro" -w /runtime -e TOKEN_SECRET="$(openssl rand -hex 40)" "${env[@]}" -e VOGLANDER_BOOTSTRAP_ADMIN_PASSWORD="$QA_PASSWORD" maven:3.9.11-eclipse-temurin-17 java -Duser.home=/runtime/home -XX:TieredStopAtLevel=1 -Xmx860m -XX:ActiveProcessorCount=2 -jar /candidate.jar --server.port=19091 --logging.level.root=WARN --local.sip.client.ip=127.0.0.1 --voglander.protocol-lab.push.auto=false --voglander.vision-plugins.enabled=false --voglander.onvif.discovery-enabled=false --voglander.device-map.enabled=true --voglander.image.enabled=true --voglander.tianyan.region-catalog-seed-enabled=true "${extra[@]}" >/dev/null
bash ready.sh "$name"
