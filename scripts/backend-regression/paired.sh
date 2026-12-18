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
test -f "$VOG_APIFOX_CONTRACT"
test ! -L "$VOG_APIFOX_CONTRACT"
repo=$(cd "$VOG_MAVEN_REPOSITORY" && pwd -P)
test -d "$repo/io/github/lunasaw"
mkdir -m 700 "$out"
out=$(cd "$out" && pwd -P)
case "$out/" in "$root/"*) echo 'Keep private results outside the repository' >&2; exit 2;; esac
image=$(docker image inspect --format '{{.Id}}' maven:3.9.11-eclipse-temurin-17)
selection=$(python3 -B "$suite/verify_paired.py" --prepare "$image" "$out")
read -r revision run_id classes <<< "$selection"
jar=/root/.m2/repository/io/github/lunasaw/onvif-server/0.1.2/onvif-server-0.1.2.jar
# Always attempt cleanup. On failure, preserve any earlier nonzero status (especially Maven's).
remove_candidate() {
  local status=$1 removed remaining
  trap - EXIT
  if ! removed=$(docker rm -fv "$container") || [[ $removed != "$container" ]] ||
     ! remaining=$(docker container ls --all --quiet --no-trunc --filter "id=$container") ||
     [[ -n $remaining ]] || ! printf '%s removed\n' "$container" > "$out/cleanup"; then
    echo "Could not confirm removal of Maven container $container" >&2
    if (( status == 0 )); then status=1; fi
  fi
  return "$status"
}

container=$(docker run --pull=never --detach --network none --hostname vog-paired \
  --add-host vog-paired:127.0.0.1 --cpus 4 --memory 3650m \
  --mount "type=bind,src=$repo,dst=/root/.m2/repository,readonly" \
  --workdir /source --env 'MAVEN_OPTS=-Xmx780m -XX:TieredStopAtLevel=1 -XX:ActiveProcessorCount=4' \
  --env ONVIF_EVENT_TEST_SERVER_JAR="$jar" --env VOG_APIFOX_CONTRACT=/tmp/input.json \
  --env VOG_APIFOX_SHA256 --label "voglander.paired.run=$run_id" "$image" sleep 2700)
trap 'remove_candidate "$?"' EXIT
docker inspect --format '{{.Id}} {{.Image}} {{.HostConfig.NetworkMode}} {{index .Config.Labels "voglander.paired.run"}}' \
  "$container" > "$out/isolation"
if [[ $(cat "$out/isolation") != "$container $image none $run_id" ]]; then
  echo 'Unexpected container, Maven image, network or run identity' >&2
  exit 2
fi
git archive "$revision" | docker exec -i "$container" tar xf -
docker cp "$VOG_APIFOX_CONTRACT" "$container:/tmp/input.json"
docker exec "$container" sha256sum "$jar" | grep -q '^df7ca14226c71e1f47d6b5e86a950cdf86228f053800d426cf125e1a3b47bad1 '
docker exec "$container" sha256sum /tmp/input.json | grep -q "^$VOG_APIFOX_SHA256 "
code=0
docker exec "$container" mvn -B -ntp -o -P'!ossrh,!backend-regression,onvif-lab' \
  -Donvif.ptz.simulator.jar="$jar" -Dtest="$classes" -Dsurefire.failIfNoSpecifiedTests=false \
  -Dvoglander.paired.run="$run_id" -Dmaven.javadoc.skip=true -Djacoco.skip=true test > "$out/maven.log" 2>&1 || code=$?
echo "$code" > "$out/maven.exit"
# A failed build can terminate before either directory exists. Keep its original exit code.
target=/source/voglander-web/target
if (( code != 0 )); then
  docker cp "$container:$target/apifox-evidence" "$out/traces" 2>/dev/null || true
  docker cp "$container:$target/surefire-reports" "$out/xml" 2>/dev/null || true
  echo "Maven exited with $code. See $out/maven.log" >&2
  exit "$code"
fi
docker cp "$container:$target/apifox-evidence" "$out/traces"
docker cp "$container:$target/surefire-reports" "$out/xml"
remove_candidate 0
python3 -B "$suite/verify_paired.py" --finish "$out"
