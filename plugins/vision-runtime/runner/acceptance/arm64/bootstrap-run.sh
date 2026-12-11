#!/bin/bash
set -euo pipefail
: "${FIXTURE_DIR:?new private fixture workspace required}"
D=$(cd "$FIXTURE_DIR" && pwd)
IMG=sha256:e46c5cbe19bc81a4422b94f45786ae3f9527352c25b740c5af3315b3065109b4
V="vog-conda-bootstrap-$(date +%s)-$$"
docker volume create "$V" > "$D/bootstrap-volume-id"
cleanup() { if [[ "${KEEP_FIXTURE_BOOTSTRAP:-0}" != 1 ]]; then docker volume rm "$V" >/dev/null 2>&1 || true; fi; }
trap cleanup EXIT
docker run --rm --pull never --network none --read-only --user 0:0 --cap-drop ALL --cap-add CHOWN \
  --mount "type=volume,src=$V,dst=/opt,volume-nocopy" --entrypoint sh "$IMG" -ceu 'chmod 0700 /opt; chown 65534:65534 /opt'
docker run --rm --pull never --network none --read-only --cap-drop ALL --security-opt no-new-privileges --user 65534:65534 \
  --memory 768m --cpus 1 --pids-limit 96 --tmpfs /tmp:rw,nosuid,nodev,exec,size=192m,mode=1777 \
  --mount "type=bind,src=$D,dst=/input,readonly" --mount "type=volume,src=$V,dst=/opt,volume-nocopy" \
  --env HOME=/tmp --entrypoint sh "$IMG" -ceu '
    test "$(id -u)" = 65534; test "$(uname -m)" = aarch64; test "$(wc -l < /proc/net/route)" = 1
    test ! -d /opt/conda
    bash /input/Miniforge3-25.3.1-0-Linux-aarch64.sh -b -p /opt/conda
    /opt/conda/bin/conda --version
  ' > "$D/bootstrap.log" 2>&1
docker run --rm --pull never --network none --read-only --cap-drop ALL --security-opt no-new-privileges --user 65534:65534 \
  --memory 256m --cpus 1 --pids-limit 32 --tmpfs /tmp:rw,nosuid,nodev,noexec,size=48m,mode=1777 \
  --mount "type=bind,src=$D,dst=/input,readonly" --mount "type=volume,src=$V,dst=/opt,readonly,volume-nocopy" \
  --entrypoint /opt/conda/bin/python "$IMG" -I -B /input/closure.py > "$D/upstream-closure.json"
tail -6 "$D/bootstrap.log"; python3 -c 'import json,sys;x=json.load(open(sys.argv[1]));print("closure",len(x),{i["name"]:i["version"] for i in x if i["name"] in ("python","pip")})' "$D/upstream-closure.json"
