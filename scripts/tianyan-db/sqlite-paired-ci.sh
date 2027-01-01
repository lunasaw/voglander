#!/usr/bin/env bash
set -Eeuo pipefail
umask 077
: "${GITHUB_ACTIONS:?use a disposable CI runner}"
[[ "$GITHUB_ACTIONS" == true ]]
: "${TY_JAR:?}" "${TY_QA_REPO:?}" "${TY_REDIS_PORT:?}" "${TY_BROWSER_EXECUTABLE:?}" "${TY_BROWSER_MODULE:?}" "${TY_REPORT:?}"
runtime="$(mktemp -d "${RUNNER_TEMP:-/tmp}/tianyan-paired.XXXXXX")"
pids=()
cleanup() { if (( ${#pids[@]} )); then kill "${pids[@]}" 2>/dev/null || true; wait "${pids[@]}" 2>/dev/null || true; fi; rm -rf "$runtime"; }
trap cleanup EXIT
mkdir -p "$runtime/home" "$(dirname "$TY_REPORT")"
export TY_BASE_URL=http://127.0.0.1:28281 TY_FULL_FIXTURE=1 TY_CHECK_ROUTE_MODES=1 TY_CHECK_MAP_FOCUS=1 TY_TIMEOUT_MS=65000
export TY_BROWSER_ORIGIN=http://127.0.0.1:28381 TY_BROWSER_USER=admin TY_BROWSER_PASSWORD=admin123 TY_BROWSER_NO_SANDBOX=1
export TY_BROWSER_LOGIN_PATH='/#/auth/login' TY_BROWSER_TY_PATH='/#/tianyan'
export TY_BROWSER_ARTIFACTS="$(dirname "$TY_REPORT")/screens"
(
 cd "$runtime"
 exec env VOG_JWT_SECRET="$(openssl rand -hex 32)" java -Duser.home="$runtime/home" -jar "$TY_JAR" \
    --spring.profiles.active=dev,repo,inte --server.address=127.0.0.1 --server.port=28281 \
    "--spring.data.redis.port=$TY_REDIS_PORT" "--gateway.gb28181.store.redis.port=$TY_REDIS_PORT" \
    "--spring.datasource.dynamic.datasource.master.url=jdbc:sqlite:$runtime/vog.db?journal_mode=WAL&busy_timeout=5000" \
    --local.sip.server.ip=127.0.0.1 --local.sip.server.listen-ip=127.0.0.1 --local.sip.server.port=25860 \
    --local.sip.client.enabled=false --local.sip.client.port=25861 --local.gateway.node-id=tianyan-paired-ci \
    --voglander.tianyan.enabled=true --voglander.tianyan.actor-ids=1,2 \
    --voglander.tianyan.fixed-fixture-enabled=true --voglander.tianyan.sample-period-seconds=2 \
    --voglander.task.enabled=true --voglander.task.runtime-enabled=true
) >"$runtime/backend.log" 2>&1 & pids+=("$!")
for i in {1..65}; do
  curl -fsS --max-time 2 "$TY_BASE_URL/api/v1/health" >/dev/null 2>&1 && break
  sleep 1
done
# Only after the final probe fails. Never copy log text or exception messages to CI.
curl -fsS --max-time 2 "$TY_BASE_URL/api/v1/health" >/dev/null || {
  health_status=$?
  if kill -0 "${pids[0]}" 2>/dev/null; then
    echo 'paired startup java=running' >&2
  else
    java_status=0
    wait "${pids[0]}" 2>/dev/null || java_status=$?
    printf 'paired startup java_exit=%d\n' "$java_status" >&2
  fi
  # Logback also writes to the disposable Java home. Read bounded tails only.
  python3 -I -S - "$runtime" >&2 2>/dev/null <<'PY' || echo 'paired startup diagnostics=unavailable' >&2
import re
import sys
from pathlib import Path

exceptions = set("""
BeanCreationException UnsatisfiedDependencyException NoSuchBeanDefinitionException NoUniqueBeanDefinitionException
BeanCurrentlyInCreationException BeanDefinitionStoreException ApplicationContextException WebServerException
BindException PortInUseException ConnectException SQLException SQLiteException CannotGetJdbcConnectionException
PoolInitializationException DataSourceLookupFailureException BeanInitializationException BeanInstantiationException
DataAccessResourceFailureException DataIntegrityViolationException BadSqlGrammarException DuplicateKeyException
ScriptStatementFailedException CannotReadScriptException UncategorizedScriptException CannotCreateTransactionException
IllegalArgumentException IllegalStateException NullPointerException IOException FileNotFoundException
ClassNotFoundException NoClassDefFoundError ExceptionInInitializerError OutOfMemoryError StackOverflowError
""".split())
components = set("""
ApplicationWeb UserInitializer SingleSiteMediaInitializer StartupOfflineDeviceInitializer SipBusinessSettingsBootstrap
SqliteSchemaInitializer SqliteSchemaContract SqliteBusinessTaskSchemaMigrator SqliteImageSchemaMigrator
SqlitePragmaConfig SqliteForeignKeys SqliteOnvifSchemaMigrator SqliteRegionalMediaSchemaMigrator
SqliteTianyanSchemaMigrator SqliteVisionPluginSchemaMigrator SqliteVisionPluginIntakeSchemaMigrator
SqliteVisionSchemaMigrator SqliteVisionRuntimeSchemaMigrator SqliteVisionOutboxDeliverySchemaMigrator
DeviceEventStore EventMaintenanceStore PluginFlowSettings PluginFlowAccess VisionPluginFlowManager VisionPluginOperations
""".split())
frame = re.compile(r"^\s*at io\.github\.lunasaw\.voglander\.[\w.]+\.([A-Za-z]+)(?:\$[\w$]+)?\."
                   r"(?:[\w$]+|<init>|<clinit>)\(\1\.java:([1-9][0-9]{0,3})\)")
failure = re.compile(r"\b([A-Za-z]+(?:Exception|Error))\b")
migration = re.compile(r"\bmigration/sqlite/1\.0\.([1-9][0-9]?)-[a-z0-9-]+\.sql\b")
versions = set("9 10 11 12 13 15 16 17 18 19 20 21 22 23 24 25 26 27 28 30 31 32 34 35 36 37 38 39 40 "
               "44 45 46 47 48 49 50 51 52 53 54 55 56 60 62 63 64 65".split())
sqlite = re.compile(r"\[(SQLITE_(?:BUSY(?:_RECOVERY|_SNAPSHOT|_TIMEOUT)?|LOCKED|ERROR|CANTOPEN|IOERR|CORRUPT|"
                    r"READONLY|NOTADB|MISMATCH|CONSTRAINT(?:_CHECK|_COMMITHOOK|_DATATYPE|_FOREIGNKEY|_FUNCTION|"
                    r"_NOTNULL|_PINNED|_PRIMARYKEY|_ROWID|_TRIGGER|_UNIQUE|_VTAB)?))\]")
signals = {}
root = Path(sys.argv[1]).resolve()
for name in ("backend.log", "logs/voglander-error.log", "home/logs/voglander/voglander-error.log"):
    try:
        path = (root / name).resolve()
        if root not in path.parents or not path.is_file():
            continue
        with path.open("rb") as log:
            log.seek(max(0, log.seek(0, 2) - 524288))
            lines = log.read(524288).decode("utf-8", "replace").splitlines()
    except OSError:
        continue
    for line in lines:
        if "APPLICATION FAILED TO START" in line or "Application run failed" in line:
            signals["startup=failed"] = None
        for kind in failure.findall(line):
            if kind in exceptions:
                signals["exception=" + kind] = None
        match = frame.match(line)
        if match and match[1] in components:
            signals["frame=" + match[1] + ":" + match[2]] = None
        for version in migration.findall(line):
            if version in versions:
                signals["migration=1.0." + version] = None
        for code in sqlite.findall(line):
            signals["sqlite=" + code] = None
print("paired startup", " ".join(list(signals)[-24:]) or "diagnostics=none")
PY
  exit "$health_status"
}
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
jq -e '([.checks[]|select(.status=="PASS")]|length)==12 and ([.checks[]|select(.status=="FAIL")]|length)==0' "$TY_REPORT" >/dev/null
