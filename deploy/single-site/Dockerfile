FROM maven:3.9.11-eclipse-temurin-17 AS build
WORKDIR /source
COPY . .
RUN apt-get update && apt-get install -y --no-install-recommends curl python3 && rm -rf /var/lib/apt/lists/*
RUN bash scripts/onvif-lab/install-sdk.sh
RUN mvn -B -Dmaven.javadoc.skip=true -DskipTests -pl voglander-web -am package

FROM eclipse-temurin:17-jre-jammy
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
COPY --from=build /source/scripts/onvif-lab/target/onvif-server.jar /opt/voglander/onvif-server.jar
COPY deploy/single-site/start.sh /opt/voglander/start.sh
COPY deploy/single-site/seed-simulator.sh /opt/voglander/seed-simulator.sh
USER 10001
ENTRYPOINT ["/bin/bash","/opt/voglander/start.sh"]
