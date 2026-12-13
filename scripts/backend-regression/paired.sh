#!/usr/bin/env bash
# Private, opt-in acceptance. No external base URL, existing service, database or credentials.
set -euo pipefail
umask 077
root=$(cd "$(dirname "$0")/../.." && pwd -P)
cd "$root"
suite=scripts/backend-regression
out=${1:?Provide a new private results directory outside the repository}
: "${VOG_APIFOX_CONTRACT:?Set the path of a private frozen export}"
: "${VOG_APIFOX_SHA256:?Set its independently verified SHA-256}"
: "${VOG_MAVEN_REPOSITORY:?Provide a pre-populated offline Maven repository}"
test "$#" = 1
: "${VOG_PAIRED_METHODS:?Select non-deferred ApifoxBusinessIT methods, comma separated}"
classes=$(cd "$suite" && python3 -B - "$VOG_PAIRED_METHODS" <<'END'
import sys
from verify_paired import active_methods
print('ApifoxBusinessIT#' + '+'.join(active_methods(sys.argv[1])))
END
)
test -f "$VOG_APIFOX_CONTRACT"
test ! -L "$VOG_APIFOX_CONTRACT"
repo=$(cd "$VOG_MAVEN_REPOSITORY" && pwd -P)
test -d "$repo/io/github/lunasaw"
test -z "$(git status --porcelain)" || { echo 'Use a clean checkout' >&2; exit 2; }
mkdir -m 700 "$out"
out=$(cd "$out" && pwd -P)
case "$out/" in "$root/"*) echo 'Keep private results outside the repository' >&2; exit 2;; esac
git rev-parse HEAD 'HEAD^{tree}' > "$out/identity"
revision=$(head -n 1 "$out/identity")
python3 -B "$suite/test_apifox_alignment.py"
python3 -B "$suite/verify_apifox.py" --output "$out/inputs.json"
jar=/root/.m2/repository/io/github/lunasaw/onvif-server/0.1.2/onvif-server-0.1.2.jar
container=$(docker run --pull=never --detach --network none --hostname vog-paired \
  --add-host vog-paired:127.0.0.1 --cpus 4 --memory 3650m \
  --mount "type=bind,src=$repo,dst=/root/.m2/repository,readonly" \
  --workdir /source --env 'MAVEN_OPTS=-Xmx780m -XX:TieredStopAtLevel=1 -XX:ActiveProcessorCount=4' \
  --env ONVIF_EVENT_TEST_SERVER_JAR="$jar" --env VOG_APIFOX_CONTRACT=/tmp/input.json \
  --env VOG_APIFOX_SHA256 maven:3.9.11-eclipse-temurin-17 sleep 2700)
trap 'docker rm -fv "$container" >/dev/null' EXIT
docker inspect --format '{{.Image}} {{.HostConfig.NetworkMode}}' "$container" > "$out/isolation"
git archive "$revision" | docker exec -i "$container" tar xf -
docker cp "$VOG_APIFOX_CONTRACT" "$container:/tmp/input.json"
docker exec "$container" sha256sum "$jar" | grep -q '^df7ca14226c71e1f47d6b5e86a950cdf86228f053800d426cf125e1a3b47bad1 '
docker exec "$container" sha256sum /tmp/input.json | grep -q "^$VOG_APIFOX_SHA256 "
code=0
docker exec "$container" mvn -B -ntp -o -P'!ossrh,!backend-regression,onvif-lab' \
  -Donvif.ptz.simulator.jar="$jar" -Dtest="$classes" -Dsurefire.failIfNoSpecifiedTests=false \
  -Dmaven.javadoc.skip=true -Djacoco.skip=true test > "$out/maven.log" 2>&1 || code=$?
echo "$code" > "$out/maven.exit"
# Preserve the original nonzero outcome while still summarizing all completed classes and their failures.
docker cp "$container:/source/voglander-web/target/apifox-evidence" "$out/traces"
docker cp "$container:/source/voglander-web/target/surefire-reports" "$out/xml"
test "$(git rev-parse HEAD)" = "$revision"
python3 -B "$suite/verify_paired.py" --methods "$VOG_PAIRED_METHODS" --evidence "$out/traces" --xml "$out/xml" --output "$out/summary.json"
exit "$code"
