#!/usr/bin/env bash
set -euo pipefail
umask 077
cd "$(dirname "$0")"
name=${1:?}
[[ $name =~ ^v4on-[0-9a-f]{12}$ ]] || exit 2
img=${VGL_RUNTIME:?missing regression image}
nodeimg=node:24-bookworm-slim
rest=$name-rest
cam=$name-cam
net=$name-net
ingest=$name-ingest
vol=$name-data
cameraFile=$name-recording
lab=$name
check(){
  [[ $(docker inspect -f '{{.HostConfig.NetworkMode}}' "$net") = none ]]
  local n
  for n in "$lab" "$cam" "$rest" "$ingest"; do
   [[ $(docker inspect -f '{{.HostConfig.NetworkMode}}' "$n") = "container:$(docker inspect -f '{{.Id}}' "$net")" ]]
  done
}
remove(){
  docker rm -fv "$lab" "$cam" "$rest" "$ingest" "$net" >/dev/null 2>&1 || true
  docker volume rm "$vol" "$cameraFile" >/dev/null 2>&1 || true
  [[ -z $(docker ps -aq --filter name="$name") && -z $(docker volume ls -q --filter name="$vol") && -z $(docker volume ls -q --filter name="$cameraFile") ]]
}
start(){
  [[ -z $(docker ps -aq --filter name="$name") && -z $(docker volume ls -q --filter name="$vol") && -z $(docker volume ls -q --filter name="$cameraFile") ]] || exit 2
  export VOGLANDER_BOOTSTRAP_ADMIN_PASSWORD="Synthetic-$(openssl rand -hex 14)"
  export ONVIF_LAB_PASSWORD="$(openssl rand -hex 16)"
  export VOGLANDER_VISION_INTERNAL_TOKEN="$(openssl rand -hex 24)"
  export VOGLANDER_ONVIF_CREDENTIAL_KEY="$(openssl rand -base64 32)"
  export VOG_JWT_SECRET="$(openssl rand -hex 32)" TOKEN_SECRET="$(openssl rand -hex 40)" VOG_ZLM_SECRET="$(openssl rand -hex 12)"
  docker run --pull never -d --network none --name "$net" --tmpfs /data:rw,nosuid,size=32m redis:7.2.11-alpine redis-server --save "" --appendonly no >/dev/null
  docker volume create "$vol" >/dev/null
  docker volume create "$cameraFile" >/dev/null
  [[ ${CANDIDATE_JAR:?} = /* && -f $CANDIDATE_JAR ]] || exit 2
  bind=(--pull never -v "$CANDIDATE_JAR:/incoming.jar:ro")
  docker run --rm --network "container:$net" "${bind[@]}" -v "$vol:/clips" -v "$cameraFile:/camera-only" --entrypoint sh --user 0 "$img" -ec '
    chown 10001:0 /camera-only
    chmod 0700 /camera-only
    cd /opt/voglander
    echo "df7ca14226c71e1f47d6b5e86a950cdf86228f053800d426cf125e1a3b47bad1  onvif-server.jar" | sha256sum -c -
    cp /incoming.jar /clips/candidate.jar
    chmod 0444 /clips/candidate.jar
    ffmpeg -loglevel error -nostdin -f lavfi -i testsrc2=size=160x90:rate=10 -t 2 -c:v libx264 -threads 1 -movflags faststart /clips/test.mp4
    ffmpeg -loglevel error -nostdin -i /clips/test.mp4 -frames:v 1 -threads 1 /clips/still.jpg
  '
  shares=(--pull never -d --network "container:$net")
  docker run "${shares[@]}" --name "$rest" -e VOGLANDER_VISION_INTERNAL_TOKEN -e VOG_ZLM_SECRET -v "$vol:/clips" -v "$PWD/peer.cjs:/peer.cjs:ro" "$nodeimg" node /peer.cjs >/dev/null
  docker run "${shares[@]}" --name "$cam" -v "$cameraFile:/data/recording" -e ONVIF_LAB_PASSWORD --entrypoint sh "$img" -ec '
    mkdir -p /data/recording
    exec java -Xms16m -Xmx80m -XX:TieredStopAtLevel=1 -XX:ActiveProcessorCount=1 -Dsun.net.httpserver.nodelay=true -jar /opt/voglander/onvif-server.jar --name "V4 Synthetic Camera" --bind 127.0.0.1 --http-port 19193 --discovery-port 0 --username synthetic --main-rtsp rtsp://127.0.0.1:18554/synth/main --sub-rtsp rtsp://127.0.0.1:18554/synth/sub --replay-rtsp rtsp://127.0.0.1:18554/synth/replay --record-directory /data/recording
  ' >/dev/null
  docker run "${shares[@]}" --name "$ingest" -e VOG_ZLM_SECRET --cpus 1 --memory=240m --entrypoint sh zlmediakit/zlmediakit@sha256:ed337b74d493cd618362327bf0ecbdfa4f6431a2d389b433fe3ee0fcc8fcee12 -ec '
    sed -e "s/^port=80$/port=19194/" -e "s/^sslport=443$/sslport=0/" -e "s/^port=554$/port=18554/" -e "s/^port=1935$/port=11935/" -e "s/^listen_ip=.*/listen_ip=127.0.0.1/" -e "s/^secret=.*/secret=$VOG_ZLM_SECRET/" ../conf/config.ini > /tmp/fixture.ini
    exec ./MediaServer -c /tmp/fixture.ini -s default.pem -l 3 -t 1
  ' >/dev/null
  docker run "${shares[@]}" --name "$lab" -v "$vol:/clips:ro" --cpus=2 --memory=950m \
    -e VOGLANDER_BOOTSTRAP_ADMIN_PASSWORD -e VOGLANDER_ONVIF_CREDENTIAL_KEY -e VOG_ZLM_SECRET -e VOG_JWT_SECRET -e TOKEN_SECRET -e VOGLANDER_VISION_INTERNAL_TOKEN \
    --entrypoint sh "$img" -ec '
    mkdir -p /data/fixture
    candidate=/clips/candidate.jar
    exec java -Duser.home=/data/home -Duser.timezone=UTC -Dsun.net.httpserver.nodelay=true -Xmx510m -XX:TieredStopAtLevel=1 -XX:ActiveProcessorCount=2 -jar "$candidate" \
      --server.port=19091 --logging.level.root=WARN --local.sip.client.ip=127.0.0.1 --voglander.protocol-lab.push.auto=false \
      --voglander.onvif.allowed-subnets=127.0.0.1/32 --voglander.onvif.discovery-enabled=true --voglander.onvif.native-uri-enabled=true \
      --voglander.vision.onvif-person-enabled=true --voglander.vision-plugins.enabled=false --voglander.onvif.lab-media-node=zlm-product \
      --voglander.onvif.lab-server-jar=/opt/voglander/onvif-server.jar --voglander.onvif.lab-main-rtsp=rtsp://127.0.0.1:18554/synth/main \
      --voglander.onvif.lab-sub-rtsp=rtsp://127.0.0.1:18554/synth/sub --voglander.onvif.lab-device-archive-directory=/data/fixture \
      --local.zlm.port=19192 --voglander.cloud-recordings.enabled=true --voglander.cloud-recordings.path=/clips
  ' >/dev/null
  check
  bash ../../coverage-1213/ready.sh "$lab"
}
case "${2:?}" in
 start)start;;
 remove)remove;;
 check)check;;
 *)exit 2;;
esac
