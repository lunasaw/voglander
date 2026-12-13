# The application under test is always mounted separately and checked by digest.
FROM eclipse-temurin:17-jre-jammy
WORKDIR /data
RUN apt-get update && apt-get install -y --no-install-recommends curl ffmpeg tzdata \
    && rm -rf /var/lib/apt/lists/* && chown 10001:0 /data
COPY --chmod=0444 onvif-server.jar /opt/voglander/onvif-server.jar
USER 10001
