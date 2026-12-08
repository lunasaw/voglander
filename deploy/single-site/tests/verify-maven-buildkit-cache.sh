#!/usr/bin/env bash
# Exercise the existing local builder on a disposable copy, using normal network access.
set -euo pipefail
repo="${1:?usage: verify-maven-buildkit-cache.sh CHECKOUT [PLATFORM]}"
platform="${2:-linux/amd64}"
case "$platform" in linux/amd64|linux/arm64|linux/arm/v7) ;; *) echo 'unsupported platform' >&2; exit 2;; esac
docker info >/dev/null
out="$(mktemp -d -t voglander-maven-cache-verification.XXXXXX)"
ctx="$out/context"
mkdir -p "$ctx"
git -C "$repo" archive HEAD | tar -xf - -C "$ctx"
cp "$repo/deploy/single-site/Dockerfile" "$ctx/deploy/single-site/Dockerfile"
build=(docker buildx build --builder "${VOG_TEST_BUILDER:-$(docker context show)}"
    --platform "$platform" --target build --progress plain --output type=cacheonly
    -f "$ctx/deploy/single-site/Dockerfile")
if [[ -n "${VOG_DOCKERHUB_PREFIX:-}" ]]; then
    build+=(--build-arg "VOG_DOCKERHUB_PREFIX=$VOG_DOCKERHUB_PREFIX")
fi
java="$(find "$ctx/voglander-web/src/main/java" -name '*.java' -print -quit)"
test -n "$java"
stamp="$(basename "$out")"
printf '\n// Maven cache acceptance baseline %s.\n' "$stamp" >> "$java"
"${build[@]}" "$ctx" 2>&1 | tee "$out/first.log"
printf '\n// Maven cache acceptance recompile.\n' >> "$java"
"${build[@]}" "$ctx" 2>&1 | tee "$out/rebuild.log"
grep -q 'BUILD SUCCESS' "$out/first.log"
grep -q 'BUILD SUCCESS' "$out/rebuild.log"
# A missing or updated artifact may be fetched; previously fetched JARs should not be downloaded again.
for step in first rebuild; do
    sed -n 's/.*Downloaded from [^:]*: \(https\{0,1\}:\/\/[^ ]*\.jar\) (.*/\1/p' "$out/$step.log" |
        LC_ALL=C sort -u > "$out/$step-jars.txt"
done
if [[ -n "$(LC_ALL=C comm -12 "$out/first-jars.txt" "$out/rebuild-jars.txt")" ]]; then
    echo "Previously downloaded Maven JARs were fetched again: $out" >&2
    exit 1
fi
printf 'Maven built twice with no repeated JAR downloads (first %s; rebuild %s). Logs: %s\n' \
    "$(wc -l < "$out/first-jars.txt")" "$(wc -l < "$out/rebuild-jars.txt")" "$out"
