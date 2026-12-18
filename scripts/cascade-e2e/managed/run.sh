#!/usr/bin/env bash
# Isolated managed cascade test. No host ports, host state, public media nodes or named volumes.
set -euo pipefail
if [[ $# -ne 1 || ! -s $1 || ! -f $1 ]]; then
    echo "Usage: $0 path/to/candidate.jar" >&2
    exit 2
fi
jar="$(cd "$(dirname "$1")" && pwd -P)/$(basename "$1")"
repo="$(cd "$(dirname "$0")/../../.." && pwd -P)"
cd "$repo"
image="${MANAGED_E2E_IMAGE:-local/vog-177-e2e:1}"
docker image inspect "$image" --format 'fixture {{.Id}}'
mounts=()
for file in scripts/cascade-e2e/managed scripts/cascade-e2e/two_voglander.py scripts/cascade-e2e/profile-g \
            scripts/lab-e2e/zlm.ini deploy/managed-media; do
    mounts+=(--mount "type=bind,src=$repo/$file,dst=/repo/$file,readonly")
done
exec docker run --pull never --rm --init --network none --memory=3100m --cpus=4 \
    "${mounts[@]}" --mount "type=bind,src=$jar,dst=/candidate.jar,readonly" "$image"
