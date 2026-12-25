#!/usr/bin/env bash
# Run only the local candidate. Never accepts a remote base URL.
set -euo pipefail
umask 077
here=$(cd "$(dirname "$0")" && pwd)
cd "$here/../.."
out=${1:?Pass a NEW absolute directory for evidence}
[[ "$out" = /* && ! -e "$out" && ! -L "$out" && "$out" != *:* ]]
mkdir -m 700 "$out"
export TESTED_COMMIT=$(git rev-parse HEAD)
export VGL_JAR="$PWD/voglander-web/target/voglander.jar"
export VGL_NEWMAN="${VGL_NEWMAN:-$here/runner/node_modules}"
export VGL_RUNTIME="${VGL_RUNTIME:-voglander-regression:$TESTED_COMMIT}"
export VGL_SHA
VGL_SHA=$(shasum -a 256 "$VGL_JAR" | cut -d' ' -f1)
[[ $TESTED_COMMIT =~ ^[0-9a-f]{40}$ && $VGL_SHA =~ ^[0-9a-f]{64}$ ]]
[[ -z ${PYTHONOPTIMIZE:-} ]]
export_snapshot=$(python3 -B "$here/summary.py" --capture-exports)
readonly export_snapshot
[[ $export_snapshot =~ ^[0-9]+:[0-9a-f]{64}$ ]]
docker image inspect "$VGL_RUNTIME" --format '{{.Id}}' > "$out/runtime.id"
python3 -B "$here/inventory.py" "$out/routes.json"
python3 -B "$here/runner/run.py" --commit "$TESTED_COMMIT" --jar "$VGL_JAR" \
    --sha256 "$VGL_SHA" --newman "$VGL_NEWMAN" --out "$out/main" \
    --only business,media,cloud,onvif-repro
for name in map edge; do
    bash "$here/$name/replay.sh" "$out/$name" > "$out/$name.log" 2>&1 || {
        echo "Failed: $name" >&2
        exit 1
    }
    test -s "$out/$name/resources.txt"
    if [[ $name == edge ]]; then grep -qx PASS "$out/$name/status.txt"; fi
done
echo "$VGL_SHA  $VGL_JAR" | shasum -a 256 -c -
VGL_EXPORT_SNAPSHOT="$export_snapshot" python3 -B "$here/summary.py" "$out"
