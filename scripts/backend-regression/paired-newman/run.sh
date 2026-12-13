#!/usr/bin/env bash
# Replay selected active Apifox scenario definitions on a disposable local candidate.
set -euo pipefail
umask 077
test "$#" = 1
case "${VOG_PAIRED_SCENARIOS:?Select 9148642 and/or 9148643}" in
  9148642|9148643|9148642,9148643|9148643,9148642) ;;
  *) echo 'Invalid, repeated or suspended scenario ID' >&2; exit 2 ;;
esac
here=$(cd "$(dirname "$0")" && pwd -P)
root=$(git rev-parse --show-toplevel)
revision=$(git rev-parse HEAD)
cd "$root"
out=$1
[[ "$out" = /* && ! -e "$out" && ! -L "$out" && "$out" != *:* && -z "${PYTHONOPTIMIZE:-}" ]]
test -z "$(git status --porcelain)" || { echo 'Use a clean checkout' >&2; exit 2; }
jar=$root/voglander-web/target/voglander.jar
src=${VOG_APIFOX_CONTRACT:?Provide the independently exported private file}
export INPUT_SHA=${VOG_APIFOX_SHA256:?Provide the independently verified SHA-256}
modules=$(cd "${VGL_NEWMAN:-$root/scripts/backend-regression/runner/node_modules}" && pwd -P)
node=${VGL_NODE:-docker.m.daocloud.io/library/node:24-bookworm-slim}
jdk=maven:3.9.11-eclipse-temurin-17
redis=redis:7.2.11-alpine
test -f "$jar" && test ! -L "$jar"
test -f "$modules/newman/package.json"
[[ "$src" = /* && -f "$src" && ! -L "$src" && "$INPUT_SHA" =~ ^[0-9a-f]{64}$ ]]
digest=$(shasum -a 256 "$jar" | cut -d' ' -f1)
[[ "$digest" =~ ^[0-9a-f]{64}$ ]]
mkdir -m 700 "$out"
out=$(cd "$out" && pwd -P)
case "$out/" in "$root/"*) echo 'Keep evidence outside the worktree' >&2; exit 2;; esac
name="vgl287-exec-$(openssl rand -hex 6)"
cleanup() {
  local rc=$? n
  trap - EXIT
  for n in "$name" "$name-redis" "$name-runner"; do
    if [[ $(docker inspect -f '{{index .Config.Labels "owner287"}}' "$n" 2>/dev/null || true) = "$name" ]]; then
      docker rm -fv "$n" >/dev/null || rc=3
    fi
  done
  rm -f "$out/seed/password" "$out/seed/username"
  if [[ -z "$(docker ps -aq --filter "label=owner287=$name")" ]]; then
    touch "$out/clean"
  else
    rc=3
  fi
  exit "$rc"
}
trap cleanup EXIT
mkdir "$out/seed"
docker image inspect "$jdk" "$redis" "$node" --format '{{.Id}}' >"$out/images"
printf '%s\n%s\n%s\n' "$revision" "$digest" "$INPUT_SHA" > "$out/inputs"
python3 -B - "$src" "$out/seed" <<'PY'
import hashlib,json,os,pathlib,sys
p=pathlib.Path(sys.argv[2])
raw=pathlib.Path(sys.argv[1]).read_bytes()
assert hashlib.sha256(raw).hexdigest()==os.environ["INPUT_SHA"]
doc=json.loads(raw)
assert (doc["projectId"],doc["branchId"])==(6629203,6336767)
groups=doc['pairedScenarios']
group_bytes=json.dumps(groups,ensure_ascii=False,sort_keys=True,separators=(',',':')).encode()
assert hashlib.sha256(group_bytes).hexdigest()=='d51dc935cee4303218e63852b37f7e08cb40311aecb4cfc7e9f7564fbe13865e'
for group in groups:
    for step in group["steps"]:
        if step["binding"]:
            assert doc["bindings"][step["binding"]]==step["mockId"]
case,=[s for g in groups for s in g['steps'] if s['binding']=='pair:login:disabled']
body=json.loads(case['customHttpRequest']['requestBody']['data'])
assert set(body)=={"username","password"}
for key,value in body.items():
    with (p/key).open('x') as f:
        f.write(value)
PY
export QA_PASSWORD="Test!$(openssl rand -hex 13)"
docker run --pull never --rm -d --name "$name-redis" --label owner287="$name" \
  --network none --tmpfs /data:rw,nosuid,noexec,size=32m "$redis" \
  redis-server --save "" --appendonly no >/dev/null
docker run --pull never -d --name "$name" --label owner287="$name" \
  --network "container:$name-redis" --memory 1300m --cpus 2 --workdir /runtime \
  --mount "type=bind,src=$jar,dst=/candidate.jar,readonly" \
  --mount "type=bind,src=$here,dst=/fixed,readonly" \
  --mount "type=bind,src=$out/seed,dst=/seed,readonly" \
  -e VOGLANDER_BOOTSTRAP_ADMIN_PASSWORD="$QA_PASSWORD" -e VGL_287_ISOLATED=1 \
  -e TOKEN_SECRET="$(openssl rand -hex 40)" -e VOG_JWT_SECRET="$(openssl rand -hex 32)" \
  -e VOGLANDER_VISION_INTERNAL_TOKEN="$(openssl rand -hex 22)" "$jdk" bash /fixed/start.sh >/dev/null
for i in {1..120}; do
  if docker exec "$name" test -f /runtime/ready287; then break; fi
  if [[ "$(docker inspect -f '{{.State.Running}}' "$name")" != true || $i = 120 ]]; then
    echo 'Isolated candidate failed to initialize' >&2
    exit 3
  fi
  sleep 1
done
test "$(docker inspect -f '{{.HostConfig.NetworkMode}}' "$name-redis")" = none
rc=0
docker run --pull never --rm --name "$name-runner" --label owner287="$name" \
  --network "container:$name-redis" -e INPUT_SHA -e QA_PASSWORD -e VOG_PAIRED_SCENARIOS -w /work \
  --mount "type=bind,src=$here/execute.cjs,dst=/work/execute.cjs,readonly" \
  --mount "type=bind,src=$modules,dst=/work/node_modules,readonly" \
  --mount "type=bind,src=$src,dst=/src.json,readonly" \
  "$node" node execute.cjs >"$out/report.json" || rc=$?
test -s "$out/report.json"
test "$(git rev-parse HEAD)" = "$revision"
test "$(shasum -a 256 "$jar" | cut -d' ' -f1)" = "$digest"
test "$(shasum -a 256 "$src" | cut -d' ' -f1)" = "$INPUT_SHA"
exit "$rc"
