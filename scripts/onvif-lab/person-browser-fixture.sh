#!/usr/bin/env bash
# Isolated runner only: use synthetic media, released camera simulator, local ZLM and official CPU model.
set -euo pipefail
fixture="$RUNNER_TEMP/onvif-person-fixture"
mkdir -p "$fixture"
curl -fsSL --retry 3 --max-time 60   https://github.com/ultralytics/assets/releases/download/v8.3.0/yolo11n.pt -o "$fixture/yolo11n.pt"
echo "0ebbc80d4a7680d14987a577cd21342b65ecfd94632bd9a8da63ae6417644ee1  $fixture/yolo11n.pt" | sha256sum -c -
# Cesium Man © 2017 Cesium, CC BY 4.0; cropped, scaled and padded.
curl -fsSL --retry 3 --max-time 60   https://raw.githubusercontent.com/KhronosGroup/glTF-Sample-Assets/main/Models/CesiumMan/screenshot/screenshot.gif   -o "$fixture/cesium-man.gif"
echo "b6d76282012e22b320b9ee999b59ef0dfacf376f4f8f91a0fc100a7008d7d2cc  $fixture/cesium-man.gif" | sha256sum -c -
cat > "$fixture/Dockerfile" <<'DOCKERFILE'
FROM python:3.12-slim-bookworm
RUN apt-get update && apt-get install -y --no-install-recommends libgl1 libglib2.0-0 && rm -rf /var/lib/apt/lists/*
RUN pip install --no-cache-dir --index-url https://download.pytorch.org/whl/cpu torch==2.6.0+cpu torchvision==0.21.0+cpu \
 && pip install --no-cache-dir ultralytics==8.3.200
ENV YOLO_CONFIG_DIR=/tmp/yolo OMP_NUM_THREADS=2 MKL_NUM_THREADS=2 PYTHONUNBUFFERED=1
WORKDIR /app
DOCKERFILE
docker build -t vog-onvif-person-browser "$fixture"
token=$(openssl rand -hex 32)
echo "::add-mask::$token"
credentials="${COMPOSE_FILE##*:}"
override="$fixture/compose.json"
jq --arg token "$token" '
 .services.voglander.environment.SPRING_APPLICATION_JSON |= (
   fromjson | .voglander.vision = {enabled:true,"fixture-tasks-enabled":true,"onvif-person-enabled":true,"internal-token":$token} |
   .voglander.task = {"runtime-enabled":true} | .voglander.image = {storage:{"local-root":"/tmp/onvif-person-evidence"}} |
   .voglander.onvif["lab-main-rtsp"] = "rtsp://127.0.0.1:18554/live/person-positive" |
   .voglander.onvif["lab-sub-rtsp"] = "rtsp://127.0.0.1:18554/live/person-empty" | tojson
 )
' "$credentials" > "$override"
export COMPOSE_FILE="$COMPOSE_FILE:$override"
echo "COMPOSE_FILE=$COMPOSE_FILE" >> "$GITHUB_ENV"
docker compose up --no-deps --force-recreate -d voglander
curl -fsS --retry 45 --retry-all-errors --retry-delay 2 --max-time 5 \
  http://127.0.0.1:18181/lab-e2e/index.html >/dev/null
docker compose cp "$fixture/cesium-man.gif" voglander:/tmp/onvif-cesium-man.gif
docker compose exec -T voglander ffmpeg -nostdin -v error -y -i /tmp/onvif-cesium-man.gif \
  -vf 'fps=1,scale=640:640:force_original_aspect_ratio=decrease,pad=640:640:(ow-iw)/2:(oh-ih)/2:color=white' \
  -frames:v 1 /tmp/onvif-person-positive.jpg
docker compose exec -T voglander ffmpeg -nostdin -v error -y -f lavfi -i color=c=steelblue:s=640x640 \
  -frames:v 1 /tmp/onvif-person-empty.jpg
for lane in positive empty; do
  docker compose exec -T -d voglander ffmpeg -nostdin -v error -re -loop 1 -framerate 15 \
    -i "/tmp/onvif-person-$lane.jpg" -c:v libx264 -threads 1 -g 15 -bf 0 -profile:v baseline \
    -pix_fmt yuv420p -tune zerolatency -f flv "rtmp://127.0.0.1:11935/live/person-$lane"
  port=38093
  [[ "$lane" != empty ]] || port=38094
  docker compose exec -T -d voglander java -jar /app/onvif-server.jar --bind 127.0.0.1 \
    --http-port "$port" --discovery-port 0 --name "Synthetic person $lane" \
    --main-rtsp "rtsp://127.0.0.1:18554/live/person-$lane" \
    --sub-rtsp "rtsp://127.0.0.1:18554/live/person-$lane"
  for attempt in {1..15}; do
    if curl -fsS --max-time 5 "http://127.0.0.1:18082/index/api/getMediaList?secret=voglander-local-lab&app=live&stream=person-$lane" \
      | jq -e '.code==0 and (.data | length > 0)' >/dev/null; then break; fi
    [[ "$attempt" -lt 15 ]] || exit 1
    sleep 2
  done
done
# Use the unmodified production HTTP handler and evidence upload; do not start unrelated workers.
cat > "$fixture/worker.py" <<'PYTHON'
import os
from http.server import ThreadingHTTPServer
from types import SimpleNamespace
from person_frame import PersonFrameDetector
from search_ops import api
app = SimpleNamespace(token=os.environ["VOG_VISION_INTERNAL_TOKEN"],
                      onvif_person=PersonFrameDetector("/fixture/yolo11n.pt"))
ThreadingHTTPServer(("127.0.0.1", 18889), api(app)).serve_forever()
PYTHON
export VOG_VISION_INTERNAL_TOKEN="$token"
docker run -d --name vog-onvif-person-worker --network "container:$(docker compose ps -q zlm)" \
  --mount "type=bind,source=$PWD/plugins/synthetic-vision,target=/app,readonly" \
  --mount "type=bind,source=$fixture,target=/fixture,readonly" \
  -e VOG_VISION_INTERNAL_TOKEN -e PYTHONPATH=/app vog-onvif-person-browser python /fixture/worker.py
for attempt in {1..15}; do
  if docker exec vog-onvif-person-worker python -c 'import socket; socket.create_connection(("127.0.0.1", 18889), 1).close()'; then exit 0; fi
  [[ "$attempt" -lt 15 ]] || exit 1
  sleep 2
done
