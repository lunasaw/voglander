#!/usr/bin/env bash
# Rebuild the tested GB28181 stack in isolation, without switching branches or touching running jars.
set -euo pipefail
umask 077
vog="$(cd "$(dirname "$0")/.." && pwd -P)"
sip="$(dirname "$vog")/sip-proxy"
# The embedded ZLM changes live on a separate branch of the same repository.
backend_ref=cac9403548e8ca115683d0d6abb9336e86ba3b5f
embedded_ref=bf790349490cd91dd90b110a67fbdccf81be8689
sip_ref=85707dae2a1d8ebbd9a1bee2f966595ae709d813
if [[ $# -eq 0 ]]; then mkdir -p "$HOME/tmp/voglander-gb"; fi
output="${1:-$HOME/tmp/voglander-gb/voglander-$(date +%Y%m%d-%H%M%S).jar}"
if [[ -e "$output" || -L "$output" || ! -d "$(dirname "$output")" ]]; then
    echo "Choose a new output jar path in an existing directory" >&2
    exit 1
fi
temp="$(mktemp -d "${TMPDIR:-/tmp}/gb-local-build.XXXXXXXX")"
trap 'rm -rf "$temp"' EXIT
mkdir "$temp/app" "$temp/sip"
base="$(git -C "$vog" merge-base "$backend_ref" "$embedded_ref")"
git -C "$vog" archive "$backend_ref" | tar -x -C "$temp/app"
git -C "$vog" diff --binary "$base" "$embedded_ref" -- | (cd "$temp/app" && git apply --whitespace=nowarn -)
git -C "$sip" archive "$sip_ref" | tar -x -C "$temp/sip"

resource="embedded-zlm/macos-arm64"
binary="${GB_ZLM_BINARY:-}"
if [[ -z "$binary" ]]; then
    binary="$temp/MediaServer"
    source_jar="$vog/.gb-local/voglander.jar"
    if [[ ! -f "$source_jar" ]]; then source_jar="$vog/voglander-web/target/embedded/voglander.jar"; fi
    unzip -p "$source_jar" "BOOT-INF/classes/$resource/MediaServer" > "$binary"
else
    binary="$(cd "$(dirname "$binary")" && pwd)/$(basename "$binary")"
fi
expected="$(sed -n 's/^zlm\.macos\.arm64\.sha256=//p' "$temp/app/voglander-web/src/main/resources/$resource/release.properties")"
if [[ -z "$expected" || "$(shasum -a 256 "$binary" | awk '{print $1}')" != "$expected" ]]; then
    echo "The MediaServer binary does not match release.properties" >&2
    exit 1
fi

version=1.8.13-event-v1-SNAPSHOT
build=(mvn -o -B -s "$temp/app/settings.xml" -DskipTests -Dgpg.skip=true -Dmaven.javadoc.skip=true)
(cd "$temp/sip" && "${build[@]}" -pl sip-common -am install)
(cd "$temp/app" && "${build[@]}" -pl voglander-web -am -Pembedded-zlm \
    -Dembedded.zlm.binary="$binary" -Dsip-proxy-common.version="$version" package)
jar="$temp/app/voglander-web/target/embedded/voglander.jar"
unzip -tqq "$jar" "BOOT-INF/lib/sip-common-$version.jar" "BOOT-INF/classes/$resource/MediaServer"
cp -n "$jar" "$output"
echo "Candidate only, no running services changed"
shasum -a 256 "$output"
