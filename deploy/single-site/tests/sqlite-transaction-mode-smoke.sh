#!/usr/bin/env bash
# Exercise the actual launcher without disclosing secrets, opening ports or running Java.
set -euo pipefail
root=$(cd "$(dirname "$0")/.." && pwd)
sandbox=$(mktemp -d)
trap 'rm -rf "$sandbox"' EXIT
cat >"$sandbox/java" <<'MOCK'
#!/usr/bin/env bash
for arg; do
  if [[ $arg == '--spring.datasource.dynamic.datasource.master.url='* ]]; then
    printf '%s\n' "$arg"; exit 0
  fi
done
exit 1
MOCK
chmod +x "$sandbox/java"
export PATH="$sandbox:$PATH"
export VOG_JWT_SECRET=00000000000000000000000000000000
export VOG_ZLM_SECRET=00000000000000000000000000000000
export VOG_ADMIN_PASSWORD=0000000000000000
export VOG_MEDIA_IP=127.0.0.1 VOG_DATA_DIR="$sandbox/data with spaces"
export VOG_SIMULATOR=false
unset VOG_SQLITE_TRANSACTION_MODE
want="--spring.datasource.dynamic.datasource.master.url=jdbc:sqlite:$VOG_DATA_DIR/app.db?journal_mode=WAL&busy_timeout=5000&transaction_mode="
[[ "$(bash "$root/start.sh")" == "${want}IMMEDIATE" ]]
[[ "$(VOG_SQLITE_TRANSACTION_MODE=DEFERRED bash "$root/start.sh")" == "${want}DEFERRED" ]]
if VOG_SQLITE_TRANSACTION_MODE=unexpected bash "$root/start.sh" >"$sandbox/result" 2>"$sandbox/error"; then
  echo 'invalid transaction mode was accepted' >&2; exit 1
fi
[[ ! -s "$sandbox/result" ]]
grep -q 'VOG_SQLITE_TRANSACTION_MODE must be' "$sandbox/error"
printf '%s\n' 'PASS: default IMMEDIATE, DEFERRED rollback, invalid mode rejected'
