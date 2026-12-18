#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")"
name=$1
[[ "$(docker inspect -f '{{.HostConfig.NetworkMode}}' "$name-redis")" == none ]]
[[ "$(docker inspect -f '{{.HostConfig.NetworkMode}}' "$name")" == "container:$(docker inspect -f '{{.Id}}' "$name-redis")" ]]
docker run --rm --pull never --volumes-from "$name":ro --network "container:$name" -v "$PWD/cleanup.cjs:/cleanup.cjs:ro" -e QA_PASSWORD node:24-bookworm-slim node /cleanup.cjs
