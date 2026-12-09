#!/bin/bash
# Containers and labels when a workspace is cleaned while it is in use.
#
#   live run          -> clean --workspace returns 75, the container keeps
#                        running and clean --stale keeps it (owner alive)
#   clean after TERM  -> the workspace is removed, a later run restarts on the
#                        same lock and works
#   orphan            -> a container whose run group was killed is removed by
#                        clean --stale
#   foreign container -> never touched, by clean --stale or clean --workspace
#
# The Maven container is replaced by a stub derived from the pinned image, so a
# run can be held open without a build; the store only has to satisfy seeding.
set -uo pipefail
set -m   # each background job gets its own process group
ROOT="$(cd "$(dirname "$0")/.." && pwd)"; cd "$ROOT"
E="$ROOT/bin/mvn-shared"; G=(python3 -I "$ROOT/lib/genstore.py"); WORK="$ROOT/work"
TAG="$$-$(date -u '+%H%M%S')"
WS="probe-cont-$TAG"; ORPHAN="probe-cont-orphan-$TAG"
STUB="luna14-clean-gate-stub:$TAG"
FOREIGN="luna14-mvn-foreign-$TAG"
PINNED="docker.m.daocloud.io/library/maven:3.9.11-eclipse-temurin-17@sha256:e4a7ace3dc0d645ed97f8d9ad0b0d3f0b14fa8d150138f27f116d7105a639b82"
INSTANCE="$(python3 -I -c 'import hashlib,sys; print(hashlib.sha256(sys.argv[1].encode()).hexdigest()[:16])' "$ROOT")"
RUN=""
fails=0
check() {
    if [ "$2" = "$3" ]; then echo "PASS $1 ($3)"; else echo "FAIL $1 (expected $2, got $3)"; fails=$((fails + 1)); fi
}
ours() { docker ps -aq --filter "label=lab.mvn-shared.instance=$INSTANCE" | wc -l | tr -d ' '; }
label() { docker inspect -f "{{index .Config.Labels \"$2\"}}" "$1" 2>/dev/null; }
container_of() { docker ps -aq --filter "label=lab.mvn-shared.instance=$INSTANCE" | head -1; }
wait_container() { local i; for i in $(seq 1 200); do [ "$(ours)" -ge 1 ] && { CID="$(container_of)"; return 0; }; sleep 0.5; done; return 1; }
ino() { python3 -I -c 'import os,sys; print(os.stat(sys.argv[1]).st_ino)' "$1"; }
stop_run() { [ -n "$RUN" ] || return 0; kill -TERM "$RUN" 2>/dev/null; wait "$RUN" 2>/dev/null; RUN=""; }
cleanup() {
    stop_run
    docker rm -f "$FOREIGN" >/dev/null 2>&1
    for c in $(docker ps -aq --filter "label=lab.mvn-shared.instance=$INSTANCE"); do docker rm -f "$c" >/dev/null 2>&1; done
    docker rmi -f "$STUB" >/dev/null 2>&1
    rm -rf "$WORK/$WS" "$WORK/$ORPHAN"; rm -f "$ROOT/logs/$WS"-*.log "$ROOT/logs/$ORPHAN"-*.log
    rm -f "$WORK/.locks/$WS.lock" "$WORK/.locks/$ORPHAN.lock"
}
trap cleanup EXIT

docker info >/dev/null 2>&1 || { echo "SKIP docker unavailable"; exit 0; }
[ -L "$ROOT/store/current" ] || { echo "SKIP no published generation (run warm first)"; exit 0; }
[ "$(ours)" -eq 0 ] || { echo "precondition: containers of this checkout already exist"; exit 2; }

docker build -q -t "$STUB" - <<EOF >/dev/null || { echo "SKIP cannot derive the stub image"; exit 0; }
FROM $PINNED
ENTRYPOINT ["/bin/sh", "-c", "sleep 600"]
EOF
export MVN_SHARED_IMAGE="$STUB"

# A container that carries none of our labels must never be touched.
docker run -d --name "$FOREIGN" --entrypoint sleep "$PINNED" 300 >/dev/null
check "foreign container started" 1 "$(docker ps -q --filter "name=^$FOREIGN$" | wc -l | tr -d ' ')"

# --- a live run owns the workspace and its container --------------------------
"$E" run --workspace "$WS" --source ./tests/probe --offline -- test > "/tmp/probe-cont-run-$TAG.out" 2>&1 & RUN=$!
wait_container || { echo "FAIL run container never appeared"; exit 1; }
check "container carries the instance label" "$INSTANCE" "$(label "$CID" lab.mvn-shared.instance)"
check "container points at the stable lock" "$WORK/.locks/$WS.lock" "$(label "$CID" lab.mvn-shared.lock)"
check "container role" "run" "$(label "$CID" lab.mvn-shared.role)"
[ -n "$(label "$CID" lab.mvn-shared.token)" ] && echo "PASS container carries an owner token" || { echo "FAIL container has no token"; fails=$((fails + 1)); }
ino_before="$(ino "$WORK/.locks/$WS.lock")"

"$E" clean --workspace "$WS" > "/tmp/probe-cont-clean-$TAG.out" 2>&1
check "clean of a running workspace is busy" 75 $?
check "the live container survived" 1 "$(ours)"
[ -d "$WORK/$WS" ] && echo "PASS busy clean left the workspace" || { echo "FAIL busy clean removed the workspace"; fails=$((fails + 1)); }
"$E" clean --stale > "/tmp/probe-cont-stale1-$TAG.out" 2>&1
check "clean --stale exit" 0 $?
check "clean --stale keeps the live container" 1 "$(ours)"
grep -q 'reap: keep .*alive' "/tmp/probe-cont-stale1-$TAG.out" && echo "PASS reaper reported the owner alive" || { echo "FAIL reaper output"; fails=$((fails + 1)); }
check "foreign container untouched by stale" 1 "$(docker ps -q --filter "name=^$FOREIGN$" | wc -l | tr -d ' ')"

# --- clean after the run ended removes the tree, not the lock ---------------
stop_run
sleep 1
check "TERM leaves no container" 0 "$(ours)"
"$E" clean --workspace "$WS" > "/tmp/probe-cont-clean2-$TAG.out" 2>&1
check "clean after the run ended" 0 $?
[ -e "$WORK/$WS" ] && { echo "FAIL workspace survived an idle clean"; fails=$((fails + 1)); } || echo "PASS idle clean removed the workspace"
[ -f "$WORK/.locks/$WS.lock" ] && echo "PASS workspace lock outlived the workspace" || { echo "FAIL workspace lock was removed"; fails=$((fails + 1)); }
[ "$(ino "$WORK/.locks/$WS.lock")" = "$ino_before" ] && echo "PASS clean did not replace the lock inode" || { echo "FAIL clean replaced the lock inode"; fails=$((fails + 1)); }
# The restart reaches the very same lock file, so clean and restart cannot end
# up on two locks. The rebuilt tree itself needs a container run, which Docker
# Desktop may refuse until it has seen the recreated bind source (known issue),
# so the lock contract is checked here and the tree is exercised under a name
# that was never removed.
"${G[@]}" lock-exec --lock "$WORK/.locks/$WS.lock" --role "restart:$WS" --timeout 0 -- true >/dev/null 2>&1
check "restart after clean takes the lock" 0 $?
[ "$(ino "$WORK/.locks/$WS.lock")" = "$ino_before" ] && echo "PASS restart took the same lock file" || { echo "FAIL restart took a new lock file"; fails=$((fails + 1)); }

# --- a killed process group orphans the container ----------------------------
"$E" run --workspace "$ORPHAN" --source ./tests/probe --offline -- test > "/tmp/probe-cont-orphan-$TAG.out" 2>&1 & RUN=$!
wait_container || { echo "FAIL orphan run container never appeared"; exit 1; }
kill -KILL -- "-$RUN"; wait "$RUN" 2>/dev/null; RUN=""; sleep 1
check "orphaned container still running" 1 "$(ours)"
"$E" clean --stale > "/tmp/probe-cont-stale2-$TAG.out" 2>&1
check "clean --stale exit after kill" 0 $?
check "orphan removed" 0 "$(ours)"
grep -q 'reap: removed .*gone' "/tmp/probe-cont-stale2-$TAG.out" && echo "PASS reaper reported the owner gone" || { echo "FAIL reaper did not report removal"; fails=$((fails + 1)); }

check "foreign container untouched at the end" 1 "$(docker ps -q --filter "name=^$FOREIGN$" | wc -l | tr -d ' ')"
for f in clean clean2 stale1 stale2; do sed "s/^/  $f: /" "/tmp/probe-cont-$f-$TAG.out" 2>/dev/null; done
echo "clean container test: $fails failure(s)"
[ "$fails" -eq 0 ]
