#!/usr/bin/env bash
# Shell contract test only: no Docker daemon, service or media is started.
set -euo pipefail
script=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd -P)
testdir=$(mktemp -d "${TMPDIR:-/tmp}/vog-skill-test.XXXXXXXX")
trap 'rm -rf -- "$testdir"' EXIT
mkdir -p "$testdir/bin" "$testdir/frontend path/apps/web-antd/tests"
touch "$testdir/frontend path/apps/web-antd/tests/"{gb28181-product-smoke,media-preview-smoke,gb28181-cloud-recording-smoke}.mjs
cat > "$testdir/bin/docker" <<'STUB'
#!/usr/bin/env bash
set -eu
printf 'docker %s | %s\n' "$PWD" "$*" >> "$VOGLANDER_TEST_TRACE"
if [[ "${1:-}" == compose && "${2:-}" != version ]]; then
  [[ "$PWD" == */deploy/single-site && " $* " == *' -p vog-e2e-'* ]]
  [[ "$VOG_EDGE_BIND" == 127.0.0.1 && "$VOG_DEVICE_BIND" == 127.0.0.1 && "$VOG_MEDIA_IP" == 127.0.0.1 ]]
  [[ -n "$VOG_ADMIN_PASSWORD" && "$VOG_ADMIN_PASSWORD" != "$VOG_JWT_SECRET" ]]
fi
STUB
cat > "$testdir/bin/git" <<'STUB'
#!/usr/bin/env bash
echo mock-commit
STUB
cat > "$testdir/bin/node" <<'STUB'
#!/usr/bin/env bash
set -eu
printf 'node %s\n' "$*" >> "$VOGLANDER_TEST_TRACE"
case "${1:-}" in
  apps/*)
    [[ "$VOG_BASE_URL" == http://127.0.0.1:* && -n "$VOG_SMOKE_OUTPUT" ]]
    if [[ "${VOGLANDER_MOCK_FAIL:-}" == yes && "$1" == *media-preview-smoke* ]]; then exit 42; fi
    ;;
esac
STUB
chmod +x "$testdir/bin/"*
export VOG_FRONTEND_DIR="$testdir/frontend path" PATH="$testdir/bin:$PATH" VOGLANDER_TEST_TRACE="$testdir/trace" TMPDIR="$testdir"
(cd / && bash "$script/product-smoke.sh")
[[ $(grep -c 'node apps/' "$VOGLANDER_TEST_TRACE") == 3 ]]
grep -q ' down --volumes' "$VOGLANDER_TEST_TRACE"
: > "$VOGLANDER_TEST_TRACE"
status=0
(cd / && VOGLANDER_MOCK_FAIL=yes bash "$script/product-smoke.sh") || status=$?
[[ "$status" == 42 && $(grep -c 'node apps/' "$VOGLANDER_TEST_TRACE") == 2 ]]
grep -q ' down --volumes' "$VOGLANDER_TEST_TRACE"
echo "PASS: product runner contract (stubbed commands), including cleanup and failure propagation."
