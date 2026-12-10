# Linux ARM64 QA assembly. Pass exact preloaded input references via build-local.sh.
ARG BACKEND_IMAGE
ARG FRONTEND_IMAGE
ARG REDIS_IMAGE
ARG SIMULATOR_IMAGE
ARG ZLM_IMAGE
FROM ${BACKEND_IMAGE} AS backend
USER root
RUN mkdir -p /onebox-ffmpeg/bin /onebox-ffmpeg/lib && cp /usr/bin/ffmpeg /onebox-ffmpeg/bin/ && ldd /usr/bin/ffmpeg | awk '{for(i=1;i<=NF;i++) if($i ~ /^\//) print $i}' | sort -u | while read -r p; do case "$p" in */ld-linux-*|*/libc.so.6|*/libm.so.6|*/libpthread.so.0|*/librt.so.1|*/libdl.so.2|*/libresolv.so.2|*/libutil.so.1) continue;; esac; cp -L "$p" /onebox-ffmpeg/lib/; done
FROM ${FRONTEND_IMAGE} AS edge
FROM ${REDIS_IMAGE} AS cache
FROM ${SIMULATOR_IMAGE} AS simulator
FROM ${ZLM_IMAGE} AS base
USER root
COPY --from=backend /opt/java/openjdk /opt/java/openjdk
COPY --from=backend /onebox-ffmpeg /opt/ffmpeg
COPY --from=edge /usr/sbin/nginx /opt/onebox/nginx/nginx
COPY --from=edge /lib/ld-musl-aarch64.so.1 /opt/onebox/nginx/lib/
COPY --from=edge /usr/lib/libpcre2-8.so.0 /usr/lib/libssl.so.3 /usr/lib/libcrypto.so.3 /usr/lib/libz.so.1 /opt/onebox/nginx/lib/
COPY --from=edge /etc/nginx/mime.types /etc/nginx/mime.types
COPY --from=cache /usr/local/bin/redis-server /usr/local/bin/redis-cli /opt/onebox/redis/
COPY --from=cache /lib/ld-musl-aarch64.so.1 /opt/onebox/redis/lib/
COPY --from=cache /usr/lib/libssl.so.3 /usr/lib/libcrypto.so.3 /opt/onebox/redis/lib/
COPY ffmpeg /usr/local/bin/ffmpeg
ENV JAVA_HOME=/opt/java/openjdk PATH=/opt/java/openjdk/bin:/usr/local/bin:/usr/bin:/bin
RUN chmod +x /usr/local/bin/ffmpeg && mkdir -p /opt/onebox/run /data/redis /recordings /run/simulator /product && chown -R 10001:10001 /opt/onebox/run /data /recordings /run/simulator /opt/media/bin
RUN command -v curl && java -version && ffmpeg -version | head -1 && /opt/onebox/nginx/lib/ld-musl-aarch64.so.1 --library-path /opt/onebox/nginx/lib /opt/onebox/nginx/nginx -v && /opt/onebox/redis/lib/ld-musl-aarch64.so.1 --library-path /opt/onebox/redis/lib /opt/onebox/redis/redis-server --version
FROM base AS suite
COPY --from=backend /opt/voglander /opt/voglander
COPY --from=backend /sim /sim
COPY --from=edge /usr/share/nginx/html /usr/share/nginx/html
COPY --from=simulator /app /app
COPY nginx.conf /opt/onebox/nginx.conf
COPY frontend.conf /opt/onebox/frontend.conf
COPY zlm.ini zlm-entrypoint.sh /product/
COPY start-onebox.sh /opt/onebox/start-onebox.sh
USER 10001:10001
WORKDIR /opt/onebox/run
EXPOSE 8080
HEALTHCHECK --interval=5s --timeout=4s --start-period=120s --retries=3 \
  CMD curl -fSs --max-time 2 http://127.0.0.1:8080/ >/dev/null && curl -fSs --max-time 2 http://127.0.0.1:8080/api/api/v1/health >/dev/null
ENTRYPOINT ["/bin/bash","/opt/onebox/start-onebox.sh"]
CMD []
