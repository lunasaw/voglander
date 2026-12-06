#!/usr/bin/env bash
# Throws away all generated files. This is only for an isolated disposable CI service.
set -Eeuo pipefail
: "${TY_JAR:?set the just-built Tianyan JAR}"
: "${TY_QA_REPO:?set the pinned QA checkout path}"
: "${TY_PG_PORT:?set loopback PostgreSQL port}"
: "${TY_REDIS_PORT:?set loopback Redis port}"
: "${TY_REPORT:?set the output report file}"
: "${GITHUB_ACTIONS:?disposable GitHub service environment required}"
[[ "${GITHUB_ACTIONS}" == "true" ]]
[[ "$TY_PG_PORT" =~ ^[0-9]{2,5}$ && "$TY_REDIS_PORT" =~ ^[0-9]{2,5}$ ]]
export VOG_JWT_SECRET="$(openssl rand -hex 32)"
runtime="$(mktemp -d "${RUNNER_TEMP:-/tmp}/tianyan-postgresql.XXXXXX")"
cleanup() {
  if [[ -n ${pid:-} ]]; then kill "$pid" 2>/dev/null || true; wait "$pid" 2>/dev/null || true; fi
  rm -rf "$runtime"
}
trap cleanup EXIT
mkdir -p "$runtime/home" "$(dirname "$TY_REPORT")"
export TY_BASE_URL=http://127.0.0.1:28281 TY_FULL_FIXTURE=1 TY_CHECK_ROUTE_MODES=1 TY_TIMEOUT_MS=65000
catalogue=()
if [[ "${TY_CHECK_FEATURE_ROLLBACK:-0}" == 1 ]]; then
  region_version="v$(printf '%031d' 0)"
  jq -n --arg version "$region_version" '{
    version:$version,asOf:"2025-01-01",publicationUri:"https://example.invalid/synthetic",
    reuseReference:"https://example.invalid/synthetic",
    regions:[
      {code:"440000",parentCode:null,level:"PROVINCE",label:"广东省"},
      {code:"440100",parentCode:"440000",level:"CITY",label:"广州市"},
      {code:"440300",parentCode:"440000",level:"CITY",label:"深圳市"},
      {code:"440600",parentCode:"440000",level:"CITY",label:"佛山市"},
      {code:"440106",parentCode:"440100",level:"DISTRICT",label:"合成演练区"}
    ]}' > "$runtime/catalogue.json"
  catalogue=(--voglander.tianyan.region-catalog-enabled=true
    "--voglander.tianyan.region-catalog-file=$runtime/catalogue.json"
    "--voglander.tianyan.region-catalog-version=$region_version"
    "--voglander.tianyan.region-catalog-sha256=$(sha256sum "$runtime/catalogue.json" | cut -d' ' -f1)")
fi
start_app() {
  local active="$1"
  (
  cd "$runtime"
  exec java -Duser.home="$runtime/home" -jar "$TY_JAR" \
    --spring.profiles.active=dev,repo,inte,lab --server.address=127.0.0.1 --server.port=28281 \
    "--spring.data.redis.port=$TY_REDIS_PORT" "--gateway.gb28181.store.redis.port=$TY_REDIS_PORT" \
    --spring.datasource.dynamic.datasource.master.driver-class-name=org.postgresql.Driver \
    "--spring.datasource.dynamic.datasource.master.url=jdbc:postgresql://127.0.0.1:$TY_PG_PORT/tianyan_smoke?sslmode=disable" \
    --spring.datasource.dynamic.datasource.master.username=fixture \
    --spring.datasource.dynamic.datasource.master.password=local-pg-ci-fixture \
    --local.sip.server.ip=127.0.0.1 --local.sip.server.listen-ip=127.0.0.1 --local.sip.server.port=25860 \
    --local.sip.client.enabled=false --local.sip.client.port=25861 --local.gateway.node-id=tianyan-isolated-postgresql \
    --voglander.protocol-lab.enabled=false "--voglander.tianyan.enabled=$active" --voglander.tianyan.actor-ids=1,2 \
    --voglander.tianyan.fixed-fixture-enabled=true --voglander.tianyan.sample-period-seconds=2 \
    --voglander.task.enabled=true --voglander.task.runtime-enabled=true "${catalogue[@]}"
  ) >"$runtime/backend-$active.log" 2>&1 & pid=$!
  for i in {1..65}; do
    curl --fail --silent --max-time 2 "$TY_BASE_URL/lab-e2e/index.html" >/dev/null && return
    kill -0 "$pid" || { echo "isolated app exited on start ($active)"; return 1; }
    sleep 1
  done
  echo "isolated app readiness timeout ($active)"
  return 1
}
stop_app() {
  kill "$pid"
  wait "$pid" || true
  unset pid
  ! curl --fail --silent --max-time 2 "$TY_BASE_URL/lab-e2e/index.html" >/dev/null
}
start_app true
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

# Compare durable application history across an explicit rollback by configuration.
# The operation uses the same disposable fixture SQL/Redis instances, not a release deployment.
if [[ "${TY_CHECK_FEATURE_ROLLBACK:-0}" == 1 ]]; then
  export TY_ROLLBACK_REPORT="$(dirname "$TY_REPORT")/feature-rollback.json"
  step=precondition
  on_rollback_error() { jq -n --arg gate "$step" '{result:"FAIL",stage:$gate}' > "$TY_ROLLBACK_REPORT"; }
  trap on_rollback_error ERR
  api() {
    curl -fsS --max-time 5 -H "Authorization: Bearer $TY_OWNER_TOKEN" "$TY_BASE_URL/api/tianyan/v1/$1"
  }
  api "regions?parentCode=440100&version=$region_version" | jq -e '.data.items | any(.[]; .code == "440106" and .level == "DISTRICT")' >/dev/null
  snapshot() {
    api 'tasks?limit=200' | jq -cSe --arg version "$region_version" '
      .data | select(.nextCursor == null) | .items | select(length >= 2)
      | select(all(.[]; .state == "STOPPED" and .cleanupState == "DONE" and .regionVersion == $version))
      | map({taskId,state,revision,cleanupState,regionVersion}) | sort_by(.taskId)'
  }
  fingerprint() {
    docker exec -i "${TY_PG_CONTAINER:?disposable PostgreSQL service id}" \
      psql -AtX -v ON_ERROR_STOP=1 -U fixture -d tianyan_smoke <<'SQL' | sha256sum | cut -d' ' -f1
SELECT kind, count(*), md5(string_agg(item, ',' ORDER BY item))
FROM (
  SELECT 'event' kind, concat_ws(':',owner_id,event_id,revision) item FROM ty_event
  UNION ALL SELECT 'task', concat_ws(':',owner_id,task_id,state,cleanup_state,revision) FROM ty_track_task
  UNION ALL SELECT 'observation', concat_ws(':',owner_id,task_id,observation_id,revision) FROM ty_observation
  UNION ALL SELECT 'evidence', concat_ws(':',owner_id,evidence_id,capture_ms,expire_ms) FROM ty_evidence
) snapshot GROUP BY kind ORDER BY kind;
SQL
  }
  before="$(snapshot)"
  before_sql="$(fingerprint)"
  step=disable-stop
  stop_app
  step=disable-start
  start_app false
  step=disable-core-auth
  # Core authentication must still be up while Tianyan reads and mutations are absent.
  export TY_OWNER_TOKEN="$(login admin admin123)"
  step=disable-capabilities
  api capabilities | jq -e '.data.enabled == false and .data.reason == "DISABLED"' >/dev/null
  deny() {
    local method="$1" path="$2" code
    code="$(curl -sS --max-time 5 -X "$method" -o "$runtime/deny.json" -w "%{http_code}" \
        -H "Authorization: Bearer $TY_OWNER_TOKEN" "$TY_BASE_URL/api/tianyan/v1/$path")"
    echo "Disabled route $method $path: HTTP $code"
    [[ "$code" == 404 ]] && jq -e '.code == 404 and .data == null' "$runtime/deny.json" >/dev/null
  }
  step=disable-read
  deny GET 'tasks'
  step=disable-write
  deny POST 'tasks'
  step=disable-history
  test "$before_sql" = "$(fingerprint)"
  step=reenabled
  stop_app
  start_app true
  export TY_OWNER_TOKEN="$(login admin admin123)"
  api capabilities | jq -e '.data.enabled == true' >/dev/null
  test "$before" = "$(snapshot)"
  test "$before_sql" = "$(fingerprint)"
  snapshot | jq -Se --arg backend "$TY_BACKEND_SHA" --arg hash "$before_sql" '
    {result:"PASS_FOR_FEATURE_TOGGLE_SCOPE",backendSha:$backend,historyDigest:$hash,
     sameAppBinary:true,coreAuthWhileDisabled:true,disabledReadAndWriteDenied:true,
     persistedRegionVersionLength:32,
     retainedTaskCount:length,historyUnchanged:true}' > "$TY_ROLLBACK_REPORT"
  trap - ERR
fi
