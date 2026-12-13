#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")"
name=$1
[[ $name == bs-verify-* ]]
[[ "$(docker inspect -f '{{.HostConfig.NetworkMode}}' "$name-redis")" == none ]]
[[ "$(docker inspect -f '{{.HostConfig.NetworkMode}}' "$name")" == "container:$(docker inspect -f '{{.Id}}' "$name-redis")" ]]
docker run --rm --pull never --network "container:$name" -v "$PWD/lab.cjs:/lab.cjs:ro" -e QA_PASSWORD node:24-bookworm-slim node /lab.cjs
