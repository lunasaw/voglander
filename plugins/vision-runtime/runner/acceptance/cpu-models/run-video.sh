#!/bin/bash
set -euo pipefail
: "${MODEL_FIXTURE_DIR:?prepared isolated model fixture directory required}"
: "${CONDA_FIXTURE_DIR:?directory from the ARM64 Conda public fixture required}"
D=$(cd "$MODEL_FIXTURE_DIR" && pwd)
PREP=$(cd "$CONDA_FIXTURE_DIR" && pwd)
FFMPEG_BIN=${FFMPEG_BIN:-ffmpeg}
IMG=sha256:e46c5cbe19bc81a4422b94f45786ae3f9527352c25b740c5af3315b3065109b4
RUN=vg-model-video-$(date +%s)-$$
B="$RUN-bootstrap"; W="$RUN-prefix"; G="$RUN-generator"; C="$RUN-build"; T="$RUN-probe"
cleanup() {
 docker rm -f "$C" "$T" >/dev/null 2>&1 || true
 docker volume rm "$W" "$B" "$G" >/dev/null 2>&1 || true
 echo "dedicated_resources_remaining=$( { docker ps -aq --filter name="$RUN"; docker volume ls -q --filter name="$RUN"; } | wc -l | tr -d ' ')"
}
trap cleanup EXIT
printf '%s  %s\n' 'a57c9e3d6c0c449c0283fd07e0bfa30d95eb8d547a14e8dc06c606405d01a7f0' "$PREP/Miniforge3-25.3.1-0-Linux-aarch64.sh" | shasum -a 256 -c -
for v in "$B" "$W" "$G"; do
 docker volume create "$v" >/dev/null
 docker run --rm --pull never --network none --read-only --user 0:0 --cap-drop ALL --cap-add CHOWN \
  --mount "type=volume,src=$v,dst=/stage,volume-nocopy" --entrypoint sh "$IMG" -ceu 'chmod 0700 /stage; chown 65534:65534 /stage'
done
BASE=(--pull never --network none --read-only --cap-drop ALL --security-opt no-new-privileges --user 65534:65534 --memory 768m --cpus 1 --pids-limit 64 --env HOME=/tmp --env XDG_CACHE_HOME=/tmp)
docker run --rm "${BASE[@]}" --tmpfs /tmp:rw,nosuid,nodev,exec,size=192m,mode=1777 \
 --mount "type=volume,src=$B,dst=/opt,volume-nocopy" --mount "type=bind,src=$PREP,dst=/bootstrap,readonly" --entrypoint sh "$IMG" -ceu '
  test "$(wc -l < /proc/net/route)" = 1
  bash /bootstrap/Miniforge3-25.3.1-0-Linux-aarch64.sh -b -p /opt/conda
 ' > "$D/bootstrap.log" 2>&1
docker run --name "$C" "${BASE[@]}" --tmpfs /tmp:rw,nosuid,nodev,noexec,size=96m,mode=1777 \
 --mount "type=volume,src=$B,dst=/opt/conda,volume-subpath=conda,readonly" --mount "type=volume,src=$W,dst=/opt/vision,volume-nocopy" \
 --mount "type=bind,src=$PREP/bundle,dst=/run/vision/bundle,readonly" --mount "type=bind,src=$PREP/work,dst=/control,readonly" \
 --mount "type=bind,src=$D,dst=/fixture,readonly" --env CONDA_OFFLINE=true --env CONDA_NO_PLUGINS=true \
 --env CONDARC=/opt/vision/condarc --env CONDA_PKGS_DIRS=/opt/vision/pkgs --entrypoint sh "$IMG" -ceu '
  umask 077; test "$(wc -l < /proc/net/route)" = 1
  test ! -e /opt/vision/env; test ! -e /opt/vision/pkgs; mkdir /opt/vision/pkgs; test -z "$(ls -A /opt/vision/pkgs)"
  echo "PREFIX_EMPTY=true CACHE_EMPTY=true ARCH=$(uname -m)"
  cp /control/condarc /control/explicit.txt /opt/vision/
  /opt/conda/bin/conda --no-plugins create --yes --offline --no-default-packages --copy --prefix /opt/vision/env --file /opt/vision/explicit.txt
  /opt/vision/env/bin/python -I -m pip install --no-index --find-links /fixture/wheelhouse --only-binary=:all: --require-hashes --no-deps --no-cache-dir --no-compile --disable-pip-version-check -r /fixture/requirements.lock
  /opt/vision/env/bin/python -I -m pip check
 ' > "$D/install.log" 2>&1 || { tail -30 "$D/install.log"; exit 1; }
docker run --rm "${BASE[@]}" --tmpfs /tmp:rw,nosuid,nodev,noexec,size=32m,mode=1777 \
 --mount "type=volume,src=$W,dst=/opt/vision/env,volume-subpath=env,readonly" --mount "type=bind,src=$D,dst=/fixture,readonly" \
 --mount "type=volume,src=$G,dst=/generated,volume-nocopy" \
 --entrypoint /opt/vision/env/bin/python "$IMG" -B /fixture/generate_video.py
for k in person face; do
 dims=480x480; if [ "$k" = face ]; then dims=320x320; fi
 docker run --rm "${BASE[@]}" --mount "type=volume,src=$G,dst=/generated,readonly,volume-nocopy" --entrypoint cat "$IMG" "/generated/$k.bgr" > "$D/$k.bgr"
 "$FFMPEG_BIN" -v error -nostdin -y -protocol_whitelist file,pipe -f rawvideo -pixel_format bgr24 -video_size "$dims" -framerate 10 -i "$D/$k.bgr" -frames:v 44 \
  -an -c:v libx264 -threads 1 -preset ultrafast -tune zerolatency -g 10 -bf 0 -sc_threshold 0 -pix_fmt yuv420p -movflags +faststart "$D/$k.mp4"
 "$FFMPEG_BIN" -v error -nostdin -y -protocol_whitelist file,pipe -i "$D/$k.mp4" -an -c copy -bsf:v h264_mp4toannexb -muxdelay 0 -muxpreload 0 -f mpegts "$D/$k.ts"
done
docker run --name "$T" "${BASE[@]}" --tmpfs /tmp:rw,nosuid,nodev,noexec,size=32m,mode=1777 \
 --mount "type=volume,src=$W,dst=/opt/vision/env,volume-subpath=env,readonly" --mount "type=bind,src=$D,dst=/fixture,readonly" \
 --entrypoint sh "$IMG" -ceu '
  test "$(uname -m)" = aarch64; test "$(wc -l < /proc/net/route)" = 1
  test ! -d /opt/conda && test ! -d /opt/vision/pkgs
  /opt/vision/env/bin/python -I -B /fixture/analyze_video.py
 ' > "$D/video-result.json" 2>"$D/video-result.err" || { cat "$D/video-result.err"; tail -20 "$D/video-result.json"; exit 1; }
docker inspect "$C" "$T" --format '{{.HostConfig.NetworkMode}} read-only-root={{.HostConfig.ReadonlyRootfs}} uid={{.Config.User}} {{range .Mounts}}{{.Destination}} rw={{.RW}} {{end}}' > "$D/container-modes.txt"
cat "$D/container-modes.txt"
grep -E 'PREFIX_EMPTY|No broken requirements found' "$D/install.log"
python3 - "$D/video-result.json" <<'PY2'
import json,sys
r=json.load(open(sys.argv[1]))
for kind,ch in r["channels"].items():
 for route,item in ch.items(): print(kind,route,item["decoded"],len(item["events"]),item["negativeCount"],item["events"][0]["seconds"],item["events"][11]["seconds"],item.get("firstBeforeProducerEnd"),[x["matchesDetectionInput"] for x in item["seekChecks"]])
print("failures",r["failures"])
PY2
