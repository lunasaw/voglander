#!/usr/bin/env bash
set -Eeuo pipefail
umask 077
: "${GITHUB_ACTIONS:?use a disposable CI runner}"
[[ "$GITHUB_ACTIONS" == true ]]
: "${TY_CATALOG_PATH:?}" "${TY_JAR:?}" "${TY_QA_REPO:?}" "${TY_REDIS_PORT:?}" "${TY_BROWSER_EXECUTABLE:?}" "${TY_BROWSER_MODULE:?}" "${TY_REPORT:?}"
runtime="$(mktemp -d "${RUNNER_TEMP:-/tmp}/tianyan-paired.XXXXXX")"
pids=()
cleanup() { if (( ${#pids[@]} )); then kill "${pids[@]}" 2>/dev/null || true; wait "${pids[@]}" 2>/dev/null || true; fi; rm -rf "$runtime"; }
trap cleanup EXIT
mkdir -p "$runtime/home" "$(dirname "$TY_REPORT")"
export TY_BASE_URL=http://127.0.0.1:28281 TY_FULL_FIXTURE=1 TY_FULL_REGION_CATALOG=1 TY_CHECK_ROUTE_MODES=1 TY_CHECK_MAP_FOCUS=1 TY_TIMEOUT_MS=65000
export TY_BROWSER_ORIGIN=http://127.0.0.1:28381 TY_BROWSER_USER=admin TY_BROWSER_PASSWORD=admin123 TY_BROWSER_NO_SANDBOX=1
export TY_BROWSER_LOGIN_PATH='/#/auth/login' TY_BROWSER_TY_PATH='/#/tianyan'
export TY_BROWSER_ARTIFACTS="$(dirname "$TY_REPORT")/screens"
(
 cd "$runtime"
 exec env VOG_JWT_SECRET="$(openssl rand -hex 32)" java -Duser.home="$runtime/home" -jar "$TY_JAR" \
    --spring.profiles.active=dev,repo,inte,lab --server.address=127.0.0.1 --server.port=28281 \
    "--spring.data.redis.port=$TY_REDIS_PORT" "--gateway.gb28181.store.redis.port=$TY_REDIS_PORT" \
    "--spring.datasource.dynamic.datasource.master.url=jdbc:sqlite:$runtime/vog.db?journal_mode=WAL&busy_timeout=5000" \
    --local.sip.server.ip=127.0.0.1 --local.sip.server.listen-ip=127.0.0.1 --local.sip.server.port=25860 \
    --local.sip.client.enabled=false --local.sip.client.port=25861 --local.gateway.node-id=tianyan-paired-ci \
    --voglander.protocol-lab.enabled=false --voglander.tianyan.enabled=true --voglander.tianyan.actor-ids=1,2 \
    --voglander.tianyan.fixed-fixture-enabled=true --voglander.tianyan.sample-period-seconds=2 \
    --voglander.tianyan.region-catalog-enabled=true "--voglander.tianyan.region-catalog-file=$TY_CATALOG_PATH" \
    --voglander.tianyan.region-catalog-version=areacodes-2025-cc0 \
    --voglander.tianyan.region-catalog-sha256=cc0426b5055258e73bf0dfe725d4c453b65088e86aa357d326ef5ba6de63ab6c \
    --voglander.task.enabled=true --voglander.task.runtime-enabled=true
) >"$runtime/backend.log" 2>&1 & pids+=("$!")
for i in {1..65}; do
  curl -fsS --max-time 2 "$TY_BASE_URL/lab-e2e/index.html" >/dev/null 2>&1 && break
  sleep 1
done
curl -fsS --max-time 2 "$TY_BASE_URL/lab-e2e/index.html" >/dev/null
login() {
  jq -nc --arg u "$1" --arg p "$2" '{username:$u,password:$p}' |
    curl --fail --silent -H 'Content-Type: application/json' --data-binary @- "$TY_BASE_URL/auth/login" |
    jq -er '.data.accessToken'
}
second_pass="$(openssl rand -hex 8)"
export TY_OWNER_TOKEN="$(login admin admin123)"
test -n "$TY_OWNER_TOKEN"
jq -nc --arg p "$second_pass" '{username:"ty_second_fixture",password:$p,nickname:"synthetic second actor",status:1,roleIds:[]}' |
  curl --fail --silent -H 'Content-Type: application/json' -H "Authorization: Bearer $TY_OWNER_TOKEN" --data-binary @- "$TY_BASE_URL/user" |
  jq -e '.code==0 and .data==2' >/dev/null
export TY_OTHER_TOKEN="$(login ty_second_fixture "$second_pass")"
test -n "$TY_OTHER_TOKEN"
node scripts/tianyan-db/sqlite-paired-proxy.mjs & pids+=("$!")
for i in {1..12}; do curl -fsS "$TY_BROWSER_ORIGIN/" >/dev/null 2>&1 && break; sleep 1; done
node "$TY_QA_REPO/scripts/tianyan/paired-acceptance.mjs"
jq -e '([.checks[]|select(.status=="PASS")]|length)==13 and ([.checks[]|select(.status=="FAIL")]|length)==0' "$TY_REPORT" >/dev/null
