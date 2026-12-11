#!/bin/bash
set -euo pipefail
: "${FIXTURE_DIR:?prepared disposable fixture directory required}"
: "${JAVA_FIXTURE_DEPS:?readonly compiled runtime dependency directory required}"
D=$(cd "$FIXTURE_DIR" && pwd)
PY=sha256:14dd6748857d2faf9ce022e3487dc479fb717628cc8aef6de5c04a7bd4e2a116
JAVA=sha256:e46c5cbe19bc81a4422b94f45786ae3f9527352c25b740c5af3315b3065109b4
FIXTURE_DIGEST=$(cat "$D/python/artifact_validation.py" "$D/python"/schemas/*.json "$D/python/intake"/{broker_wire,receipt_projection,validator_child}.py "$D/validator-wheelhouse/requirements.lock" | shasum -a 256 | awk '{print $1}')
echo "validator_fixture_sha256=$FIXTURE_DIGEST"
RUN="vbr-$(date +%s)-$$"
V="$RUN-validator"; B="$RUN-broker"; J="$RUN-java"; W="$RUN-wire"; E="$RUN-exchange"
BASE=(--pull never --env "VALIDATOR_FIXTURE_DIGEST=$FIXTURE_DIGEST" --network none --cap-drop ALL --security-opt no-new-privileges --read-only --user 65534:65534 --cpus 1 --memory 384m --pids-limit 64)
TMP=(--tmpfs /tmp:rw,nosuid,nodev,noexec,size=96m,mode=1777 --tmpfs /native:rw,nosuid,nodev,exec,size=96m,mode=1777)
cleanup() {
  docker logs "$V" > "$D/validator.log" 2>&1 || true
  docker logs "$B" > "$D/broker.log" 2>&1 || true
  docker logs "$J" > "$D/java.log" 2>&1 || true
  docker rm -f "$J" "$V" "$B" >/dev/null 2>&1 || true
  docker volume rm "$W" "$E" >/dev/null 2>&1 || true
  left=$( (docker ps -aq --filter "name=$RUN"; docker volume ls -q --filter "name=$RUN") | wc -l | tr -d ' ')
  echo "fixture_resources_after_cleanup=$left" | tee -a "$D/result.txt"
}
trap cleanup EXIT
docker run --rm "${BASE[@]}" "${TMP[@]}" --mount "type=bind,src=$D/python,dst=/src,readonly" \
  --mount "type=bind,src=$D/validator-wheelhouse,dst=/whl,readonly" --entrypoint sh "$PY" -ceu '
    python -m pip install --quiet --no-index --only-binary=:all: --require-hashes --no-compile --target /native/deps --find-links /whl -r /whl/requirements.lock
    PYTHONPATH=/native/deps:/src:/src/tests PYTHONDONTWRITEBYTECODE=1 python -c "
from test_artifact_validation import fixture,payload
from hashlib import sha256
from zipfile import ZipFile
from io import BytesIO
import base64,json
f,m=fixture()
good=payload(f,m)
bad=payload(f,m,corrupt=\"models/a.onnx\")
print(json.dumps(dict(good=base64.b64encode(good).decode(),bad=base64.b64encode(bad).decode(),manifest=sha256(ZipFile(BytesIO(good)).read(\"plugin.yaml\")).hexdigest())))
"
  ' > "$D/synthetic.json"
D="$D" python3 - <<'PY'
from pathlib import Path
from hashlib import sha256
from json import loads
from base64 import b64decode
import os
root=Path(os.environ["D"])
v=loads((root/"synthetic.json").read_text())
for k in ("good","bad"):
    b=b64decode(v[k],validate=True)
    assert len(b)<64*1024
    (root/"java"/(k+".zip")).write_bytes(b)
    print(k, len(b), sha256(b).hexdigest())
(root/"java"/"manifest-sha.txt").write_text(v["manifest"]+"\n")
PY
docker volume create --driver local --opt type=tmpfs --opt device=tmpfs \
  --opt o=size=4m,uid=65534,gid=65534,mode=0700,noexec,nosuid,nodev "$E" >/dev/null
docker volume create --driver local --opt type=tmpfs --opt device=tmpfs \
  --opt o=size=128k,uid=65534,gid=65534,mode=0700,noexec,nosuid,nodev "$W" >/dev/null
docker run -d --name "$V" "${BASE[@]}" "${TMP[@]}" \
  --mount "type=volume,src=$E,dst=/exchange,volume-nocopy" \
  --mount "type=bind,src=$D/python,dst=/src,readonly" \
  --mount "type=bind,src=$D/validator-wheelhouse,dst=/whl,readonly" --entrypoint sh "$PY" -ceu '
    umask 077
    python -m pip install --quiet --no-index --only-binary=:all: --require-hashes --no-compile --target /native/deps --find-links /whl -r /whl/requirements.lock
    test ! -e /wire
    test ! -e /var/run/docker.sock
    echo "VALIDATOR no network other than loopback; nonroot; no /wire and no daemon socket."
    PYTHONPATH=/native/deps:/src/intake:/src PYTHONDONTWRITEBYTECODE=1 exec python /src/fixture_validator.py
  ' > "$D/validator-id"
docker run -d --name "$B" "${BASE[@]}" "${TMP[@]}" \
  --mount "type=volume,src=$E,dst=/exchange,volume-nocopy" --mount "type=volume,src=$W,dst=/wire,volume-nocopy" \
  --mount "type=bind,src=$D/python,dst=/src,readonly" \
  --mount "type=bind,src=$D/broker-wheelhouse,dst=/whl,readonly" --entrypoint sh "$PY" -ceu '
    umask 077
    python -m pip install --quiet --no-index --only-binary=:all: --require-hashes --no-compile --target /native/deps --find-links /whl -r /whl/requirements.lock
    PYTHONPATH=/native/deps:/src/intake:/src PYTHONDONTWRITEBYTECODE=1 exec python /src/fixture_broker.py
  ' > "$D/broker-id"
docker run --name "$J" "${BASE[@]}" "${TMP[@]}" --entrypoint sh \
  --mount "type=volume,src=$W,dst=/wire,readonly,volume-nocopy" \
  --mount "type=bind,src=$D/java,dst=/src,readonly" \
  --mount "type=bind,src=$JAVA_FIXTURE_DEPS,dst=/deps,readonly" "$JAVA" -ceu '
    umask 077
    test "$(id -u)" = 65534
    test "$(wc -l < /proc/net/route)" = 1
    test ! -e /exchange
    test ! -e /var/run/docker.sock
    echo "JAVA aarch64 no network other than loopback; no exchange mount or daemon socket."
    mkdir -p /tmp/classes
    javac -J-Xmx192m -cp "/deps/*" -d /tmp/classes /src/*.java
    for i in 1 2 3 4 5 6 7 8 9 10 11 12 13 14 15; do test -S /wire/intake.sock && break; sleep .2; done
    test -S /wire/intake.sock
    java -Dorg.sqlite.tmpdir=/native -Xmx128m -XX:ActiveProcessorCount=1 -cp "/tmp/classes:/deps/*" io.github.lunasaw.voglander.web.api.vision.plugin.intake.BrokerageWireE2E
  ' > "$D/java-call.log" 2>&1 || { tail -24 "$D/java-call.log"; exit 1; }
test "$(docker wait "$V")" = 0
test "$(docker wait "$B")" = 0
docker inspect "$J" "$B" "$V" --format '{{.Name}} network={{.HostConfig.NetworkMode}} rootfs_ro={{.HostConfig.ReadonlyRootfs}} uid={{.Config.User}} {{range .Mounts}} {{.Destination}} {{end}}' | tee "$D/result.txt"
grep -E '^JAVA' "$D/java-call.log" | tee -a "$D/result.txt"
docker logs "$V" | grep '^VALIDATOR' | tee -a "$D/result.txt"
docker logs "$B" | grep '^BROKER' | tee -a "$D/result.txt"
