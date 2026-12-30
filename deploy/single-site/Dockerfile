ARG VOG_DOCKERHUB_PREFIX=""
ARG VOG_BUILD_STAGE=build
FROM ${VOG_DOCKERHUB_PREFIX}maven:3.9.11-eclipse-temurin-17 AS build
RUN apt-get update && apt-get install -y --no-install-recommends git python3 \
    && rm -rf /var/lib/apt/lists/*
WORKDIR /source
COPY . .
# Reuse only downloaded Maven artifacts; keep credential/config files out of the cache.
ARG TARGETOS
ARG TARGETARCH
ARG TARGETVARIANT
ARG VOG_MAVEN_CACHE_SCOPE=central
RUN --mount=type=cache,id=voglander-single-site-maven17-v1-${VOG_MAVEN_CACHE_SCOPE}-${TARGETOS}-${TARGETARCH}${TARGETVARIANT},target=/root/.m2/repository,sharing=locked \
    --mount=type=secret,id=vog_maven_settings,target=/run/secrets/vog_maven_settings \
    --mount=type=tmpfs,target=/tmp/sip-sdk \
    set -eu; \
    if [ -f /run/secrets/vog_maven_settings ]; then export MAVEN_ARGS="-s /run/secrets/vog_maven_settings"; fi; \
    PYTHONPATH=scripts/backend-regression python3 -B -c 'from pathlib import Path; import prepare_sip; prepare_sip.install(Path("/tmp/sip-sdk"), Path("/root/.m2/repository"))'; \
    mvn -B -Dmaven.repo.local=/root/.m2/repository -Ponvif-lab -Dmaven.javadoc.skip=true -DskipTests -pl voglander-web -am package

# Supply one resolved, sealed generation's repository as a named build context.
FROM scratch AS vog_maven_snapshot
FROM ${VOG_DOCKERHUB_PREFIX}maven:3.9.11-eclipse-temurin-17 AS build-snapshot
WORKDIR /source
COPY . .
RUN --network=none --mount=type=bind,from=vog_maven_snapshot,target=/snapshot,ro \
    --mount=type=tmpfs,target=/private-m2 \
    cp -R /snapshot/. /private-m2/ && chmod -R u+w /private-m2 && \
    mvn -o -B -Dmaven.repo.local=/private-m2 -Ponvif-lab -Dmaven.javadoc.skip=true -DskipTests -pl voglander-web -am package

FROM ${VOG_BUILD_STAGE} AS selected-build

FROM ${VOG_DOCKERHUB_PREFIX}eclipse-temurin:17-jre-jammy
WORKDIR /data
RUN apt-get update && apt-get install -y --no-install-recommends curl tzdata ffmpeg \
    && rm -rf /var/lib/apt/lists/* \
    && mkdir -p /data /opt/voglander /sim \
    && chown 10001:0 /data \
    && ffmpeg -v error -f lavfi -i testsrc2=size=640x360:rate=25 -t 20 -an \
      -c:v libx264 -profile:v baseline -pix_fmt yuv420p -g 25 -bf 0 -threads 2 /sim/live.mp4 \
    && ffmpeg -v error -f lavfi -i smptebars=size=640x360:rate=25 -t 30 -an \
      -c:v libx264 -profile:v baseline -pix_fmt yuv420p -g 25 -bf 0 -threads 2 /sim/archive.mp4
COPY --from=selected-build /source/voglander-web/target/voglander.jar /opt/voglander/voglander.jar
COPY --from=selected-build /source/voglander-web/target/onvif-server.jar /opt/voglander/onvif-server.jar
COPY deploy/single-site/start.sh /opt/voglander/start.sh
COPY deploy/single-site/seed-simulator.sh /opt/voglander/seed-simulator.sh
USER 10001
ENTRYPOINT ["/bin/bash","/opt/voglander/start.sh"]
