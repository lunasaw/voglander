#!/usr/bin/env bash
# Disposable CI only. Starts one loopback application with a fresh SQLite database.
set -Eeuo pipefail
umask 077
[[ "${GITHUB_ACTIONS:-}" == true ]] || { echo 'Use a disposable GitHub Actions runner'; exit 2; }
: "${TY_JAR:?}" "${TY_REDIS_PORT:?}" "${TY_LOAD_BACKEND_SHA:?}" "${TY_LOAD_REPORT:?}"
mode="${1:-}"
[[ "$mode" == baseline || "$mode" == fixture50 ]] || exit 2
[[ "$TY_REDIS_PORT" =~ ^[0-9]{2,5}$ && "$TY_LOAD_BACKEND_SHA" =~ ^[0-9a-f]{40}$ ]]
runtime="$(mktemp -d "${RUNNER_TEMP:-/tmp}/tianyan-soak.XXXXXX")"
cleanup() {
  if [[ -n ${pid:-} ]]; then kill "$pid" 2>/dev/null || true; wait "$pid" 2>/dev/null || true; fi
  rm -rf "$runtime"
}
trap cleanup EXIT
mkdir -p "$runtime/home" "$(dirname "$TY_LOAD_REPORT")"
export TY_LOAD_BASE=http://127.0.0.1:28291 TY_LOAD_DB=SQLite TY_LOAD_MAX_RSS_MIB=900
export TY_LOAD_JAR_SHA256="$(sha256sum "$TY_JAR" | cut -d' ' -f1)"
export TY_LOAD_STAGGER_MS=150
jvm=(-Xms128m -Xmx448m -XX:ActiveProcessorCount=4 -XX:NativeMemoryTracking=summary)
jq -n --args '{maxRssMiB:900,jvmArgs:$ARGS.positional}' -- "${jvm[@]}" > "$TY_LOAD_REPORT.runtime.json"
args=(--workspace)
fixture=()
if [[ "$mode" == fixture50 ]]; then
  : "${TY_EVENT_FIXTURE_ARGS:?supply the pinned harness arguments}"
  read -r -a extra <<< "$TY_EVENT_FIXTURE_ARGS"
  args+=("${extra[@]}")
  export TY_LOAD_SECONDS=1930
  fixture=(--voglander.tianyan.load-fixture-enabled=true --voglander.tianyan.load-fixture-owner=1
    --voglander.tianyan.load-fixture-run=LOAD-001 --voglander.tianyan.load-fixture-rounds=360
    --voglander.tianyan.load-fixture-period-ms=5000 --voglander.tianyan.load-fixture-initial-delay-ms=45000)
else
  export TY_LOAD_SECONDS=1800
fi
(
  cd "$runtime"
  exec env VOG_JWT_SECRET="$(openssl rand -hex 32)" java "${jvm[@]}" -Duser.home="$runtime/home" -jar "$TY_JAR" \
      --spring.profiles.active=dev,repo,inte,lab --server.address=127.0.0.1 --server.port=28291 \
      "--spring.data.redis.port=$TY_REDIS_PORT" "--gateway.gb28181.store.redis.port=$TY_REDIS_PORT" \
      "--spring.datasource.dynamic.datasource.master.url=jdbc:sqlite:$runtime/vog.db?journal_mode=WAL&busy_timeout=5000" \
      --local.sip.server.ip=127.0.0.1 --local.sip.server.listen-ip=127.0.0.1 --local.sip.server.port=25870 \
      --local.sip.client.enabled=false --local.sip.client.port=25871 --local.gateway.node-id=tianyan-soak-ci \
      --voglander.protocol-lab.enabled=false --voglander.tianyan.enabled=true --voglander.tianyan.actor-ids=1,2 \
      --voglander.tianyan.fixed-fixture-enabled=false --voglander.tianyan.sample-period-seconds=2 \
      --voglander.task.enabled=true --voglander.task.runtime-enabled=true "${fixture[@]}"
) >"$runtime/backend.log" 2>&1 & pid=$!
export TY_LOAD_PID="$pid"
for i in {1..65}; do
  curl -fsS --max-time 2 "$TY_LOAD_BASE/lab-e2e/index.html" >/dev/null 2>&1 && break
  kill -0 "$pid" || { echo 'Isolated application exited during startup'; exit 1; }
  sleep 1
done
curl -fsS --max-time 2 "$TY_LOAD_BASE/lab-e2e/index.html" >/dev/null
login() {
  jq -nc --arg u "$1" --arg p "$2" '{username:$u,password:$p}' |
    curl -fsS -H 'Content-Type: application/json' --data-binary @- "$TY_LOAD_BASE/auth/login" |
    jq -er '.data.accessToken'
}
second_pass="$(openssl rand -hex 8)"
TY_LOAD_OWNER_TOKEN="$(login admin admin123)"
export TY_LOAD_OWNER_TOKEN
jq -nc --arg p "$second_pass" '{username:"ty_second_fixture",password:$p,nickname:"synthetic second actor",status:1,roleIds:[]}' |
  curl -fsS -H 'Content-Type: application/json' -H "Authorization: Bearer $TY_LOAD_OWNER_TOKEN" --data-binary @- "$TY_LOAD_BASE/user" |
  jq -e '.code==0 and .data==2' >/dev/null
TY_LOAD_SECOND_TOKEN="$(login ty_second_fixture "$second_pass")"
export TY_LOAD_SECOND_TOKEN
rc=0
node scripts/tianyan/load/run.mjs "${args[@]}" || rc=$?
jcmd "$pid" VM.native_memory summary scale=MB > "$TY_LOAD_REPORT.native-memory.txt" || true
test "$rc" -eq 0
jq -e '.result=="PASS_FOR_DECLARED_SYNTHETIC_SCOPE" and .cleanup.engineBothStopped==true' "$TY_LOAD_REPORT" >/dev/null
kill "$pid"
wait "$pid" || true
unset pid
! curl -fsS --max-time 2 "$TY_LOAD_BASE/lab-e2e/index.html" >/dev/null 2>&1
