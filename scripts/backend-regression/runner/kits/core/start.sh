#!/usr/bin/env bash
set -eu
cd "$(dirname "$0")"
name=${1:?isolated name required}
docker run --pull never -d --rm --network none --name "$name-redis" --tmpfs /data:rw,nosuid,noexec,size=32m redis:7.2.11-alpine redis-server --save "" --appendonly no
docker run --pull never -d --name "$name" --network "container:$name-redis" -v "$VGL_JAR:/candidate.jar:ro" -v "$PWD/trace.xml:/trace.xml:ro" --volume /runtime -w /runtime -e TOKEN_SECRET="$(openssl rand -hex 40)" -e VOGLANDER_BOOTSTRAP_ADMIN_PASSWORD="$QA_PASSWORD" maven:3.9.11-eclipse-temurin-17 java -XX:TieredStopAtLevel=1 -Xmx825m -XX:ActiveProcessorCount=2 -jar /candidate.jar --logging.config=file:/trace.xml --server.port=19091 --local.sip.client.ip=127.0.0.1 --logging.level.org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping=TRACE
bash capture.sh "$name"
