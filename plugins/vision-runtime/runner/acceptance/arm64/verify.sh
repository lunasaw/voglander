#!/bin/bash
set -euo pipefail
: "${FIXTURE_DIR:?new disposable fixture directory required}"
: "${VOG_REPOSITORY:?local Voglander Git repository containing reviewed #151 required}"
D=$(cd "$FIXTURE_DIR" && pwd)
HERE=$(cd "$(dirname "$0")" && pwd)
test -z "$(ls -A "$D")"
# Public package/fixture artifacts only; runtime UID needs traverse access to read this bind mount.
umask 022
chmod 0755 "$D"
cd "$D"
A=792aba156c396b8dd689235f21bf4edfab154dfa
F=plugins/vision-runtime/runner
N=Miniforge3-25.3.1-0-Linux-aarch64.sh
IMAGE=sha256:e46c5cbe19bc81a4422b94f45786ae3f9527352c25b740c5af3315b3065109b4
mkdir -p bundle/app bundle/samples bundle/runtime/cpu/{conda-pkgs,wheelhouse} work
git -C "$VOG_REPOSITORY" show "$A:$F/offline_runner.py" > offline_runner.py
git -C "$VOG_REPOSITORY" show "$A:$F/fixtures/selftest.py" > bundle/app/selftest.py
for n in positive negative expected; do git -C "$VOG_REPOSITORY" show "$A:$F/fixtures/$n.json" > "bundle/samples/$n.json"; done
cp "$HERE/"{closure.py,audit-packages.py} .
cleanup() {
  if test -s bootstrap-volume-id; then
      V=$(cat bootstrap-volume-id)
      case "$V" in vog-conda-bootstrap-*) docker volume rm "$V" >/dev/null 2>&1 || true;; esac
  fi
}
trap cleanup EXIT
# Network is used only here to fetch the public immutable bootstrap and later the public packages.
curl -fLsS --max-time 150 --proto '=https' "https://github.com/conda-forge/miniforge/releases/download/25.3.1-0/$N" -o "$N"
printf '%s  %s\n' a57c9e3d6c0c449c0283fd07e0bfa30d95eb8d547a14e8dc06c606405d01a7f0 "$N" | shasum -a 256 -c -
KEEP_FIXTURE_BOOTSTRAP=1 bash "$HERE/bootstrap-run.sh"
cmp "$HERE/upstream-closure.json" upstream-closure.json
W=typing_extensions-4.16.0-py3-none-any.whl
curl -fLsS --max-time 45 --proto '=https' \
  "https://pypi.tuna.tsinghua.edu.cn/packages/49/d3/b8441a820a491ddfc024b0b0cf0393375b75ea13866d9c66727e54c2fc80/$W" -o "bundle/runtime/cpu/wheelhouse/$W"
H=481caa481374e813c1b176ada14e97f1f67a4539ce9cfeb3f350d78d6370c2e8
printf '%s  %s\n' "$H" "bundle/runtime/cpu/wheelhouse/$W" | shasum -a 256 -c -
printf 'typing_extensions==4.16.0 --hash=sha256:%s\n' "$H" > bundle/runtime/cpu/pip.lock
python3 - <<'PY' > mirror-fetch.log
import concurrent.futures, hashlib, json, pathlib, subprocess
root=pathlib.Path("bundle/runtime/cpu/conda-pkgs")
rows=json.load(open("upstream-closure.json"))
def fetch(row):
    assert row["subdir"] in ("linux-aarch64","noarch") and pathlib.PurePosixPath(row["fn"]).name==row["fn"]
    url="https://mirrors.tuna.tsinghua.edu.cn/anaconda/cloud/conda-forge/"+row["subdir"]+"/"+row["fn"]
    p=root/row["fn"]
    subprocess.run(["curl","-fLsS","--max-time","45","--retry","1","--proto","=https",url,"-o",str(p)],check=True)
    digest=hashlib.sha256(p.read_bytes()).hexdigest()
    assert digest==row["sha256"]
    return p.stat().st_size,url,digest
with concurrent.futures.ThreadPoolExecutor(max_workers=4) as pool:
    complete=list(pool.map(fetch,rows))
for result in complete: print(*result)
print("TUNA_VERIFIED",len(complete),sum(x[0] for x in complete))
PY
V=$(cat bootstrap-volume-id)
docker run --rm --pull never --network none --read-only --cap-drop ALL --security-opt no-new-privileges --user 65534:65534 \
  --memory 256m --cpus 1 --pids-limit 32 --tmpfs /tmp:rw,nosuid,nodev,noexec,size=48m,mode=1777 \
  --mount "type=bind,src=$D,dst=/input,readonly" --mount "type=volume,src=$V,dst=/opt,readonly,volume-nocopy" \
  --entrypoint /opt/conda/bin/python "$IMAGE" -I -B /input/audit-packages.py > audit-packages.log
python3 - <<'PY'
import hashlib,importlib.util,json,pathlib
p=pathlib.Path("offline_runner.py")
spec=importlib.util.spec_from_file_location("reviewed",p)
m=importlib.util.module_from_spec(spec);spec.loader.exec_module(m)
root=pathlib.Path("bundle").resolve()
items=["runtime/cpu/conda-pkgs/"+r["fn"] for r in json.load(open("upstream-closure.json"))]
(root/"runtime/cpu/explicit-local.txt").write_text("@EXPLICIT\n"+"\n".join(items)+"\n")
wheels={"runtime/cpu/wheelhouse/typing_extensions-4.16.0-py3-none-any.whl"}
conda=set(items)
index={k:hashlib.sha256((root/k).read_bytes()).hexdigest() for k in conda|wheels}
profile={"explicitLocal":"runtime/cpu/explicit-local.txt","pipLock":"runtime/cpu/pip.lock"}
explicit,install_wheels=m.read_locks(root,profile,conda,wheels,index)
assert install_wheels
pathlib.Path("work/explicit.txt").write_text(explicit)
pathlib.Path("work/condarc").write_text("channels: []\ndefault_channels: []\ncreate_default_packages: []\noffline: true\n")
PY
bash "$HERE/offline-run.sh"
