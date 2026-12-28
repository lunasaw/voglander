#!/usr/bin/env bash
# Rebuild the tested GB28181 stack in isolation, without switching branches or touching running jars.
set -euo pipefail
umask 077
vog="$(cd "$(dirname "$0")/.." && pwd -P)"
sip="$(dirname "$vog")/sip-proxy"
mode="${GB_LOCAL_SOURCE:-release}"
# Use the development POMs only for local SDK snapshots. Never overwrite a Central release.
sip_ref=85707dae2a1d8ebbd9a1bee2f966595ae709d813
if [[ $# -eq 0 ]]; then mkdir -p "$HOME/tmp/voglander-gb"; fi
output="${1:-$HOME/tmp/voglander-gb/voglander-$(date +%Y%m%d-%H%M%S).jar}"
if [[ -e "$output" || -L "$output" || ! -d "$(dirname "$output")" ]]; then
    echo "Choose a new output jar path in an existing directory" >&2
    exit 1
fi
temp="$(mktemp -d "${TMPDIR:-/tmp}/gb-local-build.XXXXXXXX")"
trap 'rm -rf "$temp"' EXIT
mkdir "$temp/app"
case "$mode" in
    release|workspace) backend_ref="$(git -C "$vog" rev-parse HEAD)" ;;
    pinned)
        # Historical bundle before embedded ZLM was part of the release tree.
        backend_ref=cac9403548e8ca115683d0d6abb9336e86ba3b5f
        embedded_ref=bf790349490cd91dd90b110a67fbdccf81be8689
        ;;
    *) echo "GB_LOCAL_SOURCE must be release, pinned or workspace" >&2; exit 1 ;;
esac
git -C "$vog" archive "$backend_ref" | tar -x -C "$temp/app"
if [[ "$mode" == pinned ]]; then
    base="$(git -C "$vog" merge-base "$backend_ref" "$embedded_ref")"
    git -C "$vog" diff --binary "$base" "$embedded_ref" -- | (cd "$temp/app" && git apply --whitespace=nowarn -)
fi
if [[ "$mode" != release ]]; then
    mkdir "$temp/sip"
    git -C "$sip" archive "$sip_ref" | tar -x -C "$temp/sip"
fi

# Only the explicit workspace build overlays local Java sources. Keep the pinned build reproducible.
overlay_java() {
    local repo="$1" ref="$2" dest="$3" file
    # -DskipTests still compiles tests, so their constructors and fixtures must match this source tree.
    local paths=(':(glob)**/src/main/java/**/*.java' ':(glob)**/src/test/java/**/*.java')
    git -C "$repo" diff --binary "$ref" -- "${paths[@]}" |
        (cd "$dest" && git apply --allow-empty --whitespace=nowarn -)
    while IFS= read -r -d '' file; do
        [[ -f "$repo/$file" && ! -L "$repo/$file" ]] || exit 1
        mkdir -p "$dest/$(dirname "$file")"
        cp "$repo/$file" "$dest/$file"
    done < <(git -C "$repo" ls-files --others --exclude-standard -z -- "${paths[@]}")
}
if [[ "$mode" == workspace ]]; then
    overlay_java "$vog" "$backend_ref" "$temp/app"
    overlay_java "$sip" "$sip_ref" "$temp/sip"
fi

resource="embedded-zlm/macos-arm64"
binary="${GB_ZLM_BINARY:-}"
if [[ -z "$binary" ]]; then
    binary="$temp/MediaServer"
    source_jar="$vog/.gb-local/voglander.jar"
    if [[ ! -f "$source_jar" ]]; then source_jar="$vog/voglander-web/target/embedded/voglander.jar"; fi
    if [[ ! -f "$source_jar" ]]; then
        echo "GB_ZLM_BINARY is required when no embedded source jar is available" >&2
        exit 1
    fi
    if ! unzip -p "$source_jar" "BOOT-INF/classes/$resource/MediaServer" > "$binary"; then
        echo "The source jar does not contain BOOT-INF/classes/$resource/MediaServer" >&2
        exit 1
    fi
else
    binary="$(cd "$(dirname "$binary")" && pwd)/$(basename "$binary")"
fi
expected="$(sed -n 's/^zlm\.macos\.arm64\.sha256=//p' "$temp/app/voglander-web/src/main/resources/$resource/release.properties")"
if [[ ! -s "$binary" ]]; then
    echo "MediaServer binary is missing or empty: $binary" >&2
    exit 1
fi
actual="$(shasum -a 256 "$binary" | awk '{print $1}')"
if [[ -z "$expected" || "$actual" != "$expected" ]]; then
    echo "The MediaServer binary does not match release.properties" >&2
    echo "expected=$expected actual=$actual" >&2
    exit 1
fi

build=(mvn -o -B -s "$temp/app/settings.xml" -DskipTests -Dgpg.skip=true -Dmaven.javadoc.skip=true)
if [[ "$mode" != release ]]; then
    version=1.8.13-event-v1-SNAPSHOT
    modules=sip-common
    if [[ "$mode" == workspace ]]; then
        modules=sip-gateway/sip-gateway-bom,sip-gateway/sip-gateway-spring-boot-starter,sip-gb28181/gb28181-client
    fi
    (cd "$temp/sip" && "${build[@]}" -pl "$modules" -am install)
    build+=(-Dsip-proxy-common.version="$version")
    if [[ "$mode" == workspace ]]; then
        build+=(-Dsip-gateway.version="$version" -Dgb28181-proxy.version="$version")
    fi
fi
(cd "$temp/app" && "${build[@]}" -pl voglander-web -am -Pembedded-zlm \
    -Dembedded.zlm.binary="$binary" package)
jar="$temp/app/voglander-web/target/embedded/voglander.jar"
candidate_binary="$temp/candidate-MediaServer"
unzip -tqq "$jar" "BOOT-INF/classes/$resource/MediaServer"
if ! unzip -p "$jar" "BOOT-INF/classes/$resource/MediaServer" > "$candidate_binary"; then
    echo "The candidate jar does not contain BOOT-INF/classes/$resource/MediaServer" >&2
    exit 1
fi
candidate_sha="$(shasum -a 256 "$candidate_binary" | awk '{print $1}')"
if [[ "$candidate_sha" != "$expected" ]]; then
    echo "The candidate jar contains an unexpected MediaServer binary" >&2
    echo "expected=$expected actual=$candidate_sha" >&2
    exit 1
fi
python3 -B - "$vog/scripts/gb-local.py" "$jar" "$mode" <<'PY'
import runpy, sys, zipfile
with zipfile.ZipFile(sys.argv[2]) as bundle:
    runpy.run_path(sys.argv[1])["check_sip_bundle"](bundle.namelist(), sys.argv[3])
PY
cp -n "$jar" "$output"
echo "Candidate only, no running services changed"
echo "Embedded ZLM SHA-256: $candidate_sha"
shasum -a 256 "$output"
