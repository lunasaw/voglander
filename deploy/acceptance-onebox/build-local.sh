#!/bin/bash
# No Docker image/container build occurs until all inputs and platform are validated.
set -euo pipefail
cd -- "$(dirname -- "$0")"
if [[ $# != 1 || ! "$1" =~ ^local-voglander-onebox:[a-z0-9][a-z0-9._-]*$ ]]; then
  echo 'Usage: build-local.sh local-voglander-onebox:<unique-qa-tag>' >&2; exit 2
fi
tag=$1
if [[ -n "${DOCKER_HOST:-}" ]]; then
  echo 'Unset DOCKER_HOST and use the intended local Docker context.' >&2; exit 2
fi
context="$(docker context show)"
endpoint="$(docker context inspect --format '{{.Endpoints.docker.Host}}' "$context")"
if [[ "$endpoint" != unix:///* ]]; then
  echo 'Acceptance requires a local Docker Unix socket.' >&2; exit 2
fi
driver="$(docker buildx inspect "$context" | awk '/^Driver:/ {print $2}')"
if [[ "$driver" != docker ]]; then
  echo 'Acceptance requires the current context’s local Docker driver.' >&2; exit 2
fi
if docker image inspect "$tag" >/dev/null 2>&1; then
  echo 'Output tag already exists; choose a new local candidate tag.' >&2; exit 2
fi
args=()
for variable in BACKEND_IMAGE FRONTEND_IMAGE REDIS_IMAGE SIMULATOR_IMAGE ZLM_IMAGE; do
  ref="$(printenv "$variable" || true)"
  if [[ -z "$ref" || "$ref" = -* || "$ref" =~ [[:space:]] ]]; then
    echo "Missing/invalid preloaded $variable" >&2; exit 2
  fi
  identity="$(docker image inspect --format '{{.Os}}/{{.Architecture}} {{.Id}}' "$ref")"
  if [[ "$identity" != 'linux/arm64 sha256:'* ]]; then
    echo "$variable is not an already-loaded Linux ARM64 image" >&2; exit 2
  fi
  printf '%s %s\n' "$variable" "$identity"
  args+=(--build-arg "$variable=$ref")
done
docker buildx build --builder "$context" --platform linux/arm64 --network none --pull=false \
  --load --provenance=false --tag "$tag" "${args[@]}" .
docker image inspect --format '{{.Os}}/{{.Architecture}} {{.Id}}' "$tag"
