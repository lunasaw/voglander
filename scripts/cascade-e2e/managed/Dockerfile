ARG JAVA_IMAGE=vog-media/backend:55bdcf6db35e
ARG MEDIA_IMAGE=zlmediakit/zlmediakit@sha256:ed337b74d493cd618362327bf0ecbdfa4f6431a2d389b433fe3ee0fcc8fcee12
FROM ${JAVA_IMAGE} AS jre
FROM ${MEDIA_IMAGE}
RUN sed -i 's#http://ports.ubuntu.com#https://ports.ubuntu.com#g;s/main universe restricted multiverse/main universe/g;s/ noble-backports//g' /etc/apt/sources.list.d/ubuntu.sources && \
    apt-get -qq update && DEBIAN_FRONTEND=noninteractive apt-get install --no-install-recommends -y \
    redis-server gstreamer1.0-plugins-good gstreamer1.0-plugins-bad gstreamer1.0-tools && \
    gst-inspect-1.0 rtspsrc && gst-inspect-1.0 h264parse && gst-inspect-1.0 flvmux && \
    rm -rf /var/lib/apt/lists/*
COPY --from=jre /opt/java/openjdk /opt/java/openjdk
COPY --from=jre /opt/voglander/onvif-server.jar /opt/onvif-server.jar
ENV PATH="/opt/java/openjdk/bin:${PATH}" TZ=UTC PYTHONDONTWRITEBYTECODE=1
ENTRYPOINT ["python3", "-B", "-u", "/repo/scripts/cascade-e2e/managed/scenario.py"]
