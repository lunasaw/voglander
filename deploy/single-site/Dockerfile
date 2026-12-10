ARG VOG_DOCKERHUB_PREFIX=""
FROM ${VOG_DOCKERHUB_PREFIX}maven:3.9.11-eclipse-temurin-17 AS build
WORKDIR /source
COPY . .
# Reuse only downloaded Maven artifacts; keep credential/config files out of the cache.
ARG TARGETOS
ARG TARGETARCH
ARG TARGETVARIANT
ARG VOG_MAVEN_CACHE_SCOPE=central
RUN --mount=type=cache,id=voglander-single-site-maven17-v1-${VOG_MAVEN_CACHE_SCOPE}-${TARGETOS}-${TARGETARCH}${TARGETVARIANT},target=/root/.m2/repository,sharing=locked \
    --mount=type=secret,id=vog_maven_settings,target=/run/secrets/vog_maven_settings \
    set --; if [ -f /run/secrets/vog_maven_settings ]; then set -- -s /run/secrets/vog_maven_settings; fi; \
    mvn "$@" -B -Dmaven.repo.local=/root/.m2/repository -Ponvif-lab -Dmaven.javadoc.skip=true -DskipTests -pl voglander-web -am package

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
COPY --from=build /source/voglander-web/target/voglander.jar /opt/voglander/voglander.jar
COPY --from=build /source/voglander-web/target/onvif-server.jar /opt/voglander/onvif-server.jar
COPY deploy/single-site/start.sh /opt/voglander/start.sh
COPY deploy/single-site/seed-simulator.sh /opt/voglander/seed-simulator.sh
USER 10001
ENTRYPOINT ["/bin/bash","/opt/voglander/start.sh"]
