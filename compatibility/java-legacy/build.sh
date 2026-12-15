#!/usr/bin/env bash
# Explicit opt-in. Only the host jar may share a classloader with the application.
set -euo pipefail
: "${1:?current application classpath required}" "${2:?new output directory required}"
base=$(cd "$(dirname "$0")" && pwd)
mkdir "$2"
javac --release 17 -proc:none -encoding UTF-8 -cp "$1" -d "$2/host" \
    "$base"/host/io/github/lunasaw/voglander/{compat,manager/manager}/*.java
jar --create --file "$2/legacy-host.jar" -C "$2/host" .
javac --release 17 -proc:none -encoding UTF-8 -cp "$2/legacy-host.jar:$1" -d "$2/facade" \
    "$base"/facade/io/github/lunasaw/voglander/{manager/manager,intergration/wrapper/gb28181/talk,web/api/device,web/api/device/map,web/api/medianode}/*.java
jar --create --file "$2/legacy-facade.jar" -C "$2/facade" .
