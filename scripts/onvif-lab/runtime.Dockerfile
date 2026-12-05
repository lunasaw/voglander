FROM eclipse-temurin:17-jre-jammy
WORKDIR /app
RUN apt-get update && apt-get install -y --no-install-recommends ffmpeg \
    && rm -rf /var/lib/apt/lists/* && mkdir -p /lab-media /app/scripts/lab-e2e \
    && ffmpeg -nostdin -f lavfi -i testsrc2=size=640x360:rate=25 -t 10 -an \
        -c:v libx264 -profile:v baseline -pix_fmt yuv420p -g 25 -bf 0 -threads 2 \
        -movflags +faststart /lab-media/test-pattern.mp4
COPY voglander.jar /app/voglander.jar
COPY onvif-server.jar /app/onvif-server.jar
COPY run-java.sh /app/scripts/lab-e2e/run-java.sh
RUN install -d -m 0750 -o 10001 /app/logs
USER 10001
ENV VOG_JAR=/app/voglander.jar
ENTRYPOINT ["/app/scripts/lab-e2e/run-java.sh"]
