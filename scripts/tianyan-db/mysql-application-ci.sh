#!/usr/bin/env bash
# Throws away all generated files. This is only for an isolated disposable CI service.
set -Eeuo pipefail
: "${TY_JAR:?set the just-built Tianyan JAR}"
: "${TY_QA_REPO:?set the pinned QA checkout path}"
: "${TY_MYSQL_PORT:?set loopback MySQL port}"
: "${TY_REDIS_PORT:?set loopback Redis port}"
: "${TY_REPORT:?set the output report file}"
: "${GITHUB_ACTIONS:?disposable GitHub service environment required}"
[[ "${GITHUB_ACTIONS}" == "true" ]]
runtime="$(mktemp -d "${RUNNER_TEMP:-/tmp}/tianyan-mysql.XXXXXX")"
cleanup() {
  if [[ -n ${pid:-} ]]; then kill "$pid" 2>/dev/null || true; wait "$pid" 2>/dev/null || true; fi
  rm -rf "$runtime"
}
trap cleanup EXIT
mkdir -p "$runtime/home" "$(dirname "$TY_REPORT")"
export TY_BASE_URL=http://127.0.0.1:28281 TY_FULL_FIXTURE=1 TY_CHECK_ROUTE_MODES=1 TY_TIMEOUT_MS=65000
(
  cd "$runtime"
  exec env VOG_JWT_SECRET="$(openssl rand -hex 32)" java -Duser.home="$runtime/home" -jar "$TY_JAR" \
    --spring.profiles.active=dev,repo,inte,lab --server.address=127.0.0.1 --server.port=28281 \
    "--spring.data.redis.port=$TY_REDIS_PORT" "--gateway.gb28181.store.redis.port=$TY_REDIS_PORT" \
    --spring.datasource.dynamic.datasource.master.driver-class-name=com.mysql.cj.jdbc.Driver \
    "--spring.datasource.dynamic.datasource.master.url=jdbc:mysql://127.0.0.1:$TY_MYSQL_PORT/tianyan_smoke?sslMode=DISABLED&allowPublicKeyRetrieval=true&serverTimezone=UTC" \
    --spring.datasource.dynamic.datasource.master.username=fixture \
    --spring.datasource.dynamic.datasource.master.password=local-ci-fixture \
    --local.sip.server.ip=127.0.0.1 --local.sip.server.listen-ip=127.0.0.1 --local.sip.server.port=25860 \
    --local.sip.client.enabled=false --local.sip.client.port=25861 --local.gateway.node-id=tianyan-isolated-mysql \
    --voglander.protocol-lab.enabled=false --voglander.tianyan.enabled=true --voglander.tianyan.actor-ids=1,2 \
    --voglander.tianyan.fixed-fixture-enabled=true --voglander.tianyan.sample-period-seconds=2 \
    --voglander.task.enabled=true --voglander.task.runtime-enabled=true
) >"$runtime/backend.log" 2>&1 & pid=$!
for i in {1..65}; do
  curl --fail --silent --max-time 2 "$TY_BASE_URL/lab-e2e/index.html" >/dev/null && break
  sleep 1
done
curl --fail --silent --max-time 2 "$TY_BASE_URL/lab-e2e/index.html" >/dev/null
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
node "$TY_QA_REPO/scripts/tianyan/paired-acceptance.mjs"
jq -e '([.checks[]|select(.status=="PASS")]|length)==11 and ([.checks[]|select(.status=="FAIL")]|length)==0' "$TY_REPORT" >/dev/null

