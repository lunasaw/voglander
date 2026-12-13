#!/usr/bin/env bash
set -eu
cd "$(dirname "$0")"
name=${1:?isolated name required}
[[ "$(docker inspect -f '{{.HostConfig.NetworkMode}}' "$name-redis")" == none ]]
docker run --pull never -d --rm --name "$name-zlm" --network "container:$name-redis" -v "$PWD/zlm.cjs:/zlm.cjs:ro" node:24-bookworm-slim node /zlm.cjs
