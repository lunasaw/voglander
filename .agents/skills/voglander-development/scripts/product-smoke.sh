#!/usr/bin/env bash
# A new loopback simulator stack; never run against a pre-existing project.
set -euo pipefail
umask 077
repo=$(cd "$(dirname "${BASH_SOURCE[0]}")/../../../.." && pwd -P)
: "${VOG_FRONTEND_DIR:?Set VOG_FRONTEND_DIR to the checked-out frontend repository}"
front=$(cd "$VOG_FRONTEND_DIR" && pwd -P)
for tool in docker openssl node python3 git; do
  command -v "$tool" >/dev/null || { echo "Missing prerequisite: $tool" >&2; exit 2; }
done
docker compose version >/dev/null
docker info >/dev/null
for t in gb28181-product-smoke media-preview-smoke gb28181-cloud-recording-smoke; do
  [[ -f "$front/apps/web-antd/tests/$t.mjs" ]] || { echo "Frontend checkout missing $t.mjs" >&2; exit 2; }
done
(cd "$front" && node --input-type=module -e 'await import("playwright")')
out=$(mktemp -d "${TMPDIR:-/tmp}/vog-product-evidence.XXXXXXXX")
project="vog-e2e-$(openssl rand -hex 8)"
port=$(python3 -c 'import socket; s=socket.socket(); s.bind(("127.0.0.1",0)); print(s.getsockname()[1])')
cd "$repo/deploy/single-site"
compose=(docker compose --env-file /dev/null -p "$project" -f compose.yml -f compose.simulator.yml)
export VOG_EDGE_BIND=127.0.0.1 VOG_DEVICE_BIND=127.0.0.1 VOG_MEDIA_IP=127.0.0.1 VOG_EDGE_PORT="$port"
export VOG_FRONTEND_DIR="$front" VOG_ADMIN_PASSWORD VOG_ZLM_SECRET VOG_JWT_SECRET
export VOG_CLOUD_RECORDINGS_ENABLED=true
VOG_ADMIN_PASSWORD=$(openssl rand -hex 20)
VOG_ZLM_SECRET=$(openssl rand -hex 32)
VOG_JWT_SECRET=$(openssl rand -hex 32)
cleanup() {
  status=$?
  cd "$repo/deploy/single-site"
  "${compose[@]}" down --volumes 2>&1 | tail -20 || echo "Cleanup failed for disposable project $project" >&2
  printf 'Evidence directory: %s (exit %s)\n' "$out" "$status"
}
trap cleanup EXIT
trap 'exit 130' INT
trap 'exit 143' TERM
printf 'backend=%s\nfrontend=%s\n' "$(git -C "$repo" rev-parse HEAD)" "$(git -C "$front" rev-parse HEAD)" > "$out/versions.txt"
"${compose[@]}" up --build -d --wait >"$out/build.log" 2>&1
"${compose[@]}" images >>"$out/versions.txt"
"${compose[@]}" exec -T backend bash /opt/voglander/seed-simulator.sh
cd "$front"
export VOG_BASE_URL="http://127.0.0.1:$port"
export NO_PROXY="${NO_PROXY:+$NO_PROXY,}localhost,127.0.0.1"
export no_proxy="${no_proxy:+$no_proxy,}localhost,127.0.0.1"
for t in gb28181-product-smoke media-preview-smoke gb28181-cloud-recording-smoke; do
  VOG_SMOKE_OUTPUT="$out/$t" node "apps/web-antd/tests/$t.mjs" | tee "$out/$t.log"
done
