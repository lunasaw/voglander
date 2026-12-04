FROM maven:3.9.11-eclipse-temurin-17 AS build
WORKDIR /source
COPY . .
RUN apt-get update && apt-get install -y --no-install-recommends curl python3 && rm -rf /var/lib/apt/lists/*
RUN bash scripts/onvif-lab/install-sdk.sh
RUN mvn -B -Dmaven.javadoc.skip=true -DskipTests -pl voglander-web -am package

FROM eclipse-temurin:17-jre-jammy
WORKDIR /app
RUN apt-get update && apt-get install -y --no-install-recommends ffmpeg \
    && rm -rf /var/lib/apt/lists/* && mkdir -p /lab-media /app/scripts/lab-e2e \
    && ffmpeg -nostdin -f lavfi -i testsrc2=size=640x360:rate=25 -t 10 -an \
        -c:v libx264 -profile:v baseline -pix_fmt yuv420p -g 25 -bf 0 -threads 2 \
        -movflags +faststart /lab-media/test-pattern.mp4
COPY --from=build /source/voglander-web/target/voglander.jar /app/voglander.jar
COPY --from=build /source/scripts/onvif-lab/target/onvif-server.jar /app/onvif-server.jar
COPY scripts/lab-e2e/run-java.sh /app/scripts/lab-e2e/run-java.sh
USER 10001
ENV VOG_JAR=/app/voglander.jar
ENTRYPOINT ["/app/scripts/lab-e2e/run-java.sh"]
