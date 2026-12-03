#!/usr/bin/env bash
# Run only with local simulator processes; two JVMs, two databases, two Redis servers.
set -euo pipefail
: "${VOG_TEST_JAR:?Set to the locally built runnable Voglander jar}"
JAVA_BIN="${JAVA_BIN:-java}"
REDIS_BIN="${REDIS_BIN:-redis-server}"
dir=$(mktemp -d "${TMPDIR:-/tmp}/vog-preset-guard.XXXXXXXX")
chmod 700 "$dir"
pids=()
cleanup() {
  for pid in "${pids[@]}"; do kill "$pid" 2>/dev/null || true; done
  wait || true
  printf 'Private test logs: %s\n' "$dir"
}
trap cleanup EXIT
export VOG_ADMIN_PASSWORD
VOG_ADMIN_PASSWORD=$(openssl rand -hex 20)
export VOG_JWT_SECRET
VOG_JWT_SECRET=$(openssl rand -hex 32)
for role in platform device; do
  if [[ "$role" == platform ]]; then
    port=28181; redis=27379; server=15060; client=15061; srv=true; lab=false
  else
    port=28182; redis=27380; server=15070; client=15071; srv=false; lab=true
  fi
  mkdir "$dir/$role"
  "$REDIS_BIN" --bind 127.0.0.1 --port "$redis" --save "" --appendonly no     --dir "$dir/$role" > "$dir/$role.redis.log" 2>&1 &
  pids+=("$!")
  "$JAVA_BIN" "-Duser.home=$dir/$role" -jar "$VOG_TEST_JAR" \
    --spring.profiles.active=prod,repo,inte --server.address=127.0.0.1 "--server.port=$port" \
    "--spring.datasource.dynamic.datasource.master.url=jdbc:sqlite:$dir/$role/app.db?journal_mode=WAL&busy_timeout=5000" \
    '--voglander.bootstrap.admin-password=${VOG_ADMIN_PASSWORD}' \
    --spring.data.redis.host=127.0.0.1 "--spring.data.redis.port=$redis" \
    --springdoc.api-docs.enabled=false --springdoc.swagger-ui.enabled=false \
    --local.zlm.enable=true --local.zlm.host=127.0.0.1 --local.zlm.port=18082 --voglander.cloud-recordings.enabled=false \
    --local.gateway.gb28181.store.type=memory --local.sip.enable=true --local.sip.enable-log=true \
    "--local.sip.server.enabled=$srv" "--local.sip.server.port=$server" \
    --local.sip.server.ip=127.0.0.1 --local.sip.server.listen-ip=127.0.0.1 \
    "--local.sip.client.enabled=$lab" "--local.sip.client.port=$client" \
    --local.sip.client.domain=127.0.0.1 --local.sip.client.listen-ip=127.0.0.1 \
    --local.sip.client.clientId=34020000001320000011 \
    "--voglander.protocol-lab.enabled=$lab" --voglander.protocol-lab.push.auto=false \
    --logging.level.io.github.lunasaw.voglander.intergration.wrapper.gb28181.trace=DEBUG \
    > "$dir/$role.log" 2>&1 &
  pids+=("$!")
done
for port in 28181 28182; do
  ready=
  for _ in $(seq 1 100); do
    if curl -sS --noproxy '*' --connect-timeout 1 --max-time 2 "http://127.0.0.1:$port/api/v1/health" >/dev/null 2>&1; then
      ready=true; break
    fi
    sleep .5
  done
  [[ "$ready" == true ]] || { echo "HTTP did not start on port $port"; exit 1; }
done
python3 "$(dirname "$0")/preset-guard-independent.py"
