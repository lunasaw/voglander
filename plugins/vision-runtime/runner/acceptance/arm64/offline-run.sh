#!/bin/bash
set -euo pipefail
: "${FIXTURE_DIR:?prepared private fixture workspace required}"
D=$(cd "$FIXTURE_DIR" && pwd)
IMG=sha256:e46c5cbe19bc81a4422b94f45786ae3f9527352c25b740c5af3315b3065109b4
BOOT=$(cat "$D/bootstrap-volume-id")
case "$BOOT" in vog-conda-bootstrap-*) ;; *) exit 3;; esac
DO="vog-conda-offline-$(date +%s)-$$"; WORK="$DO-work"
C="$DO-build"; T="$DO-test"
docker volume create "$WORK" >/dev/null
cleanup() {
  docker rm -f "$C" "$T" >/dev/null 2>&1 || true
  docker volume rm "$WORK" "$BOOT" >/dev/null 2>&1 || true
  echo "remaining_named_resources=$( { docker ps -aq --filter name=$DO; docker volume ls -q --filter name=$WORK; docker volume ls -q --filter name=$BOOT; } | wc -l | tr -d ' ')"
}
trap cleanup EXIT
docker run --rm --pull never --network none --read-only --user 0:0 --cap-drop ALL --cap-add CHOWN \
  --mount "type=volume,src=$WORK,dst=/stage,volume-nocopy" --entrypoint sh "$IMG" -ceu 'chmod 0700 /stage; chown 65534:65534 /stage'
BASE=(--pull never --network none --read-only --cap-drop ALL --security-opt no-new-privileges --user 65534:65534 --memory 640m --cpus 1 --pids-limit 64 --tmpfs /tmp:rw,nosuid,nodev,noexec,size=96m,mode=1777 --env HOME=/tmp --env XDG_CACHE_HOME=/tmp)
docker run --name "$C" "${BASE[@]}" \
  --mount "type=volume,src=$BOOT,dst=/opt/conda,volume-subpath=conda,readonly" \
  --mount "type=volume,src=$WORK,dst=/opt/vision,volume-nocopy" \
  --mount "type=bind,src=$D/bundle,dst=/run/vision/bundle,readonly" \
  --mount "type=bind,src=$D/work,dst=/control,readonly" \
  --env CONDA_OFFLINE=true --env CONDA_NO_PLUGINS=true --env CONDARC=/opt/vision/condarc --env CONDA_PKGS_DIRS=/opt/vision/pkgs \
  --entrypoint sh "$IMG" -ceu '
    umask 077
    test "$(id -u)" = 65534
    test "$(wc -l < /proc/net/route)" = 1
    test ! -e /opt/vision/env; test ! -e /opt/vision/pkgs
    mkdir /opt/vision/pkgs
    test -z "$(ls -A /opt/vision/pkgs)"
    cp /control/condarc /control/explicit.txt /opt/vision/
    echo "INSTALL_ARCH=$(uname -m) no_nonloopback_route=true prefix_before=absent cache_before=0"
    /opt/conda/bin/conda --version
    /opt/conda/bin/conda --no-plugins create --yes --offline --no-default-packages --copy --prefix /opt/vision/env --file /opt/vision/explicit.txt
    /opt/vision/env/bin/python -I -m pip install --no-index --find-links /run/vision/bundle/runtime/cpu/wheelhouse --only-binary=:all: --require-hashes --no-deps --no-cache-dir --no-compile --disable-pip-version-check -r /run/vision/bundle/runtime/cpu/pip.lock
    /opt/vision/env/bin/python -I -m pip check
    /opt/vision/env/bin/python -I -c "import sys,importlib.metadata as m; print(\"PREFIX\",sys.prefix,\"Python\",sys.version.split()[0],\"pip\",m.version(\"pip\"),\"wheel\",m.version(\"typing_extensions\"))"
    printf "installed_conda_records="; find /opt/vision/env/conda-meta -maxdepth 1 -name "*.json" | wc -l
  ' > "$D/offline-install.log" 2>&1 || { tail -34 "$D/offline-install.log"; exit 1; }
docker inspect "$C" --format 'install network={{.HostConfig.NetworkMode}} read-only-root={{.HostConfig.ReadonlyRootfs}} uid={{.Config.User}}' | tee "$D/container-modes.txt"
docker run --name "$T" "${BASE[@]}" \
  --mount "type=volume,src=$WORK,dst=/opt/vision/env,volume-subpath=env,readonly" \
  --mount "type=bind,src=$D/bundle,dst=/run/vision/bundle,readonly" \
  --entrypoint sh "$IMG" -ceu '
    test "$(id -u)" = 65534
    test "$(wc -l < /proc/net/route)" = 1
    test ! -e /opt/vision/pkgs && test ! -d /opt/conda
    /opt/vision/env/bin/python -I -B -c '"'"'import runpy,sys; sys.path.insert(0,"/run/vision/bundle"); module=sys.argv.pop(1); runpy.run_module(module,run_name="__main__",alter_sys=True)'"'"' app.selftest --positive /run/vision/bundle/samples/positive.json --negative /run/vision/bundle/samples/negative.json
  ' > "$D/selftest.json" 2>&1 || { cat "$D/selftest.json"; exit 1; }
docker inspect "$T" --format 'selftest network={{.HostConfig.NetworkMode}} read-only-root={{.HostConfig.ReadonlyRootfs}} uid={{.Config.User}} {{range .Mounts}}path={{.Destination}} rw={{.RW}} {{end}}' | tee -a "$D/container-modes.txt"
D="$D" python3 - <<'PY'
from pathlib import Path
import os,json,importlib.util
d=Path(os.environ["D"])
s=importlib.util.spec_from_file_location("reviewed",d/"offline_runner.py")
m=importlib.util.module_from_spec(s);s.loader.exec_module(m)
read=lambda f:m.checked_json((d/f).read_bytes(),m.OUTPUT)
actual=m.expected_selftest(read("selftest.json"))
expected=m.expected_selftest(read("bundle/samples/expected.json"))
assert actual==expected
print("CPU_FIXTURE_PASS canonicalExpectedSHA256="+actual,read("selftest.json"))
PY
grep -E 'INSTALL_ARCH=|No broken requirements found|PREFIX |installed_conda_records=' "$D/offline-install.log"
