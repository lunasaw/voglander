# shellcheck shell=bash
# Helpers are sourced by verify.sh. Generated credentials only enter the isolated container namespace.
set -euo pipefail
umask 077
name="v4clip-$(openssl rand -hex 6)"
net="$name-net"
vol="$name-data"
image=${VGL_RUNTIME:?missing regression image}
node_image=node:24-bookworm-slim
[[ -s "$VGL_JAR" && $VGL_JAR = /* && $VGL_SHA =~ ^[a-f0-9]{64}$ ]] || exit 2
jar="$VGL_JAR"
expected="$VGL_SHA"
[[ "$(shasum -a 256 "$jar" | cut -d' ' -f1)" = "$expected" ]]
export QA_PASSWORD="Qa7-$(openssl rand -hex 16)"
export VOGLANDER_BOOTSTRAP_ADMIN_PASSWORD="$QA_PASSWORD"
export VOG_JWT_SECRET="$(openssl rand -hex 32)" TOKEN_SECRET="$(openssl rand -hex 40)" VOG_ZLM_SECRET="$(openssl rand -hex 24)"
export CLIP_JAR_HASH=$expected
function remove_cloud_fixture(){
  local rc=$?
  trap - EXIT
  docker rm -fv "$name-run" "$name-seed" "$name" "$net" >/dev/null 2>&1 || true
  docker volume rm "$vol" >/dev/null 2>&1 || true
  local containers volumes
  containers="$(docker ps -aq --filter "name=$name")"
  volumes="$(docker volume ls -q --filter "name=$vol")"
  if [[ -n "$containers" || -n "$volumes" ]];then
    echo "Cloud test container cleanup failed" >&2
    exit 11
  fi
  printf '{"namespace":"none","removedContainers":true,"removedClipVolume":true,"exitCode":%s}\n' "$rc" >"$out/cleanup.json"
  exit "$rc"
}
function start_cloud_fixture(){
  [[ -z $(docker ps -aq --filter "name=$name") && -z $(docker volume ls -q --filter "name=$vol") ]]
  trap remove_cloud_fixture EXIT
  printf '%s\n' "$expected" >"$out/candidate.sha256"
  docker run --pull never -d --network none --tmpfs /data:rw,noexec,nosuid,size=16m --name "$net" redis:7.2.11-alpine redis-server --save '' --appendonly no >/dev/null
  docker volume create "$vol" >/dev/null
  docker run --pull never --rm --name "$name-seed" --network "container:$net" -e CLIP_JAR_HASH -v "$jar:/incoming.jar:ro" -v "$PWD/clips:/samples:ro" -v "$vol:/fixture" --entrypoint sh --user 0 "$image" -ec '
    cp /incoming.jar /fixture/subject.jar
    echo "$CLIP_JAR_HASH  /fixture/subject.jar" | sha256sum -c - >/dev/null
    chmod 0444 /fixture/subject.jar
    cd /fixture
    dir=clips/record/rtp/gb_live_34020000001320000011_34020000001320000001/2026-01-01
    mkdir -p "$dir"
    cd "$dir"
    for k in 1 2; do
      if [ "$k" = 1 ];then
          file=2026-01-01-09-00-00-1.mp4
          closed=1767258002
      else
          file=2026-01-01-09-00-06-2.mp4
          closed=1767258009
      fi
      cp "/samples/$file" "$file"
      touch -d "@$closed" "$file"
      test "$(stat -c %Y "$file")" = "$closed"
      printf "%s %s %s " "$file" "$closed" "$(stat -c %s "$file")"
      sha256sum "$file" | cut -d" " -f1
    done' >"$out/fixture.txt"
  docker run --pull never -d --name "$name" --network "container:$net" --cpus 2 --memory=950m -v "$vol:/fixture:ro"      -e TOKEN_SECRET -e VOG_JWT_SECRET -e VOG_ZLM_SECRET -e VOGLANDER_BOOTSTRAP_ADMIN_PASSWORD --entrypoint java "$image"      -Duser.home=/data/home -Duser.timezone=UTC -Dsun.net.httpserver.nodelay=true -Xmx510m -XX:TieredStopAtLevel=1 -XX:ActiveProcessorCount=2 -jar /fixture/subject.jar      --server.port=19091 --logging.level.root=WARN --local.sip.client.ip=127.0.0.1 --voglander.protocol-lab.push.auto=false      --voglander.vision-plugins.enabled=false --voglander.onvif.discovery-enabled=false      --voglander.cloud-recordings.enabled=true --voglander.cloud-recordings.path=/fixture/clips >/dev/null
  [[ $(docker inspect -f '{{.HostConfig.NetworkMode}}' "$net") = none ]]
  [[ $(docker inspect -f '{{.HostConfig.NetworkMode}}' "$name") = "container:$(docker inspect -f '{{.Id}}' "$net")" ]]
  bash ready.sh "$name"
}
