#!/usr/bin/env bash
# Install only the verified release assets; do not build SDK source in Voglander.
set -euo pipefail
version=0.1.0
revision=4f1069e8b9cf0ca7efea99464de93febabc71858
repo=https://github.com/lunasaw/Onvif-Proxy/releases/download/v$version
metadata=https://raw.githubusercontent.com/lunasaw/Onvif-Proxy/$revision
output="$(cd "$(dirname "${BASH_SOURCE[0]}")/" && pwd)/target"
work="$(mktemp -d)"
trap 'rm -rf "$work"' EXIT

get() { curl -fsSL --retry 3 --connect-timeout 10 --max-time 180 "$1" -o "$2"; }
for artifact in onvif-client onvif-server; do
    get "$repo/$artifact-$version.jar" "$work/$artifact.jar"
done
python3 - "$work" <<'PYTHON'
from hashlib import sha256
from pathlib import Path
import sys

work = Path(sys.argv[1])
hashes = {"onvif-client.jar": "4b826d19492077a1c14d9bb7fa3e034f54f0291cde9bb4bfe8cb7250eff77d6c", "onvif-server.jar": "96c1cdc6967431802d05707c6b60aedc1f3f63d59e97bb3fc8286ac0c54b0470"}
for artifact, digest in hashes.items():
    if sha256((work / artifact).read_bytes()).hexdigest() != digest:
        raise SystemExit(f"SHA256 mismatch for {artifact}")
    print(f"{artifact}: OK")
PYTHON

# Fetch canonical metadata from the release commit and apply the same version transform.
# Maven Central can replace this bootstrap once the owner enables publication there.
mkdir -p "$work"/{scripts,onvif-client,onvif-server}
for file in pom.xml onvif-client/pom.xml onvif-server/pom.xml scripts/release-version.py; do
    get "$metadata/$file" "$work/$file"
done
python3 "$work/scripts/release-version.py" --version "$version"
mvn --batch-mode "$@" install:install-file -Dfile="$work/pom.xml" -DpomFile="$work/pom.xml"
mvn --batch-mode "$@" install:install-file -Dfile="$work/onvif-client.jar" -DpomFile="$work/onvif-client/pom.xml"

mkdir -p "$output"
cp "$work/onvif-server.jar" "$output/onvif-server.jar"
