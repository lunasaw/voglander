#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")"
name=${1:?}
[[ $name =~ ^v4biz-[a-z0-9-]+$ ]]
jar="$VGL_JAR"
[[ "$(shasum -a 256 "$jar" |cut -d' ' -f1)" = "$VGL_SHA" ]]
[[ "$(shasum -a 256 vgl-synthetic.jpg |cut -d' ' -f1)" = 5df311301fad16fb25e3b5de49ff9b5462034ee486ead3f843ed94f56dbc730b ]]
docker run --pull never -d --rm --network none --name "$name-redis" --tmpfs /data:rw,nosuid,noexec,size=32m redis:7.2.11-alpine redis-server --save "" --appendonly no >/dev/null
trap 'docker rm -f "$name" "$name-redis" >/dev/null 2>&1 || true' ERR
docker run --pull never -d --name "$name" --network "container:$name-redis" --memory 900m --cpus 2 \
  -v "$jar:/candidate.jar:ro" -v "$PWD/BusinessFixtures.java:/fixtures/BusinessFixtures.java:ro" \
  -v "$PWD/log.xml:/fixtures/log.xml:ro" -v "$PWD/boot.sh:/fixtures/boot.sh:ro" -v "$PWD/vgl-synthetic.jpg:/fixtures/vgl-synthetic.jpg:ro" \
  -e TOKEN_SECRET="$(openssl rand -hex 40)" -e VOG_JWT_SECRET="$(openssl rand -hex 32)" -e OFFLINE_SYNTHETIC_ONLY=1 \
  -e FAULT_DELETE="${FAULT_DELETE:-0}" -e VOGLANDER_BOOTSTRAP_ADMIN_PASSWORD="${QA_PASSWORD:?}" \
  -w /runtime maven:3.9.11-eclipse-temurin-17 bash /fixtures/boot.sh >/dev/null
for t in {1..220}; do
  if ! docker inspect -f '{{.State.Running}}' "$name" | grep -qx true; then
    docker inspect -f '{{.State.ExitCode}} OOM={{.State.OOMKilled}}' "$name"
    false
  fi
  if docker exec "$name" test -f /runtime/ready;then echo "$name ready";exit 0;fi
  sleep 1
done
false
