#!/bin/bash
# Leftover Maven containers after an abnormal exit of `mvn-shared run`.
#   TERM to the run           -> trap removes its container, exit 143
#   SIGKILL of the run shell  -> not catchable; the docker CLI child still holds
#                                the workspace lock, so `clean --stale` keeps the
#                                container and a second run is refused (75)
#   child exits               -> the next run on that workspace succeeds
#   SIGKILL of the whole group-> container keeps running with no owner;
#                                `clean --stale` (or the next run on that
#                                workspace) removes it
#   foreign container         -> never touched (no owner label of this checkout)
# Needs a store with a generation that can run `test` offline (see README).
set -uo pipefail
set -m   # each background job gets its own process group
ROOT="$(cd "$(dirname "$0")/.." && pwd)"; cd "$ROOT"
E=bin/mvn-shared; WS=probe-orphan; O="$(mktemp -d "${TMPDIR:-/tmp}/mvn-shared-orphan.XXXXXX")"
INSTANCE="$(python3 -I -c 'import hashlib,sys; print(hashlib.sha256(sys.argv[1].encode()).hexdigest()[:16])' "$ROOT")"
FOREIGN="luna14-mvn-foreign-$$"
IMAGE_REF="docker.m.daocloud.io/library/maven:3.9.11-eclipse-temurin-17@sha256:e4a7ace3dc0d645ed97f8d9ad0b0d3f0b14fa8d150138f27f116d7105a639b82"
fails=0
check() { if [ "$2" = "$3" ]; then echo "PASS $1 ($3)"; else echo "FAIL $1 (expected $2, got $3)"; fails=$((fails + 1)); fi; }
ours() { docker ps -aq --filter "label=lab.mvn-shared.instance=$INSTANCE" | wc -l | tr -d ' '; }
wait_container() { local i; for i in $(seq 1 120); do [ "$(ours)" -ge 1 ] && return 0; sleep 0.5; done; return 1; }
# Launched directly in the background so that $! is the run shell itself:
# mvn-shared execs into lock-exec, which execs back into mvn-shared.
SLOW=(run --workspace "$WS" --source ./tests/probe --offline --)
cleanup() { docker rm -f "$FOREIGN" >/dev/null 2>&1; rm -rf "$O"; }
trap cleanup EXIT

[ "$(ours)" -eq 0 ] || { echo "precondition: containers of this checkout already exist"; exit 2; }
docker run -d --name "$FOREIGN" --entrypoint sleep "$IMAGE_REF" 300 >/dev/null
check "foreign container started" 1 "$(docker ps -q --filter "name=^$FOREIGN$" | wc -l | tr -d ' ')"

# TERM: caught, container removed.
"$E" "${SLOW[@]}" -Dprobe.sleepSeconds=60 test > "$O/term.out" 2>&1 & R=$!
wait_container; check "run container up" 1 "$(ours)"
kill -TERM "$R"; wait "$R"; check "TERM exit code" 143 $?
sleep 1; check "TERM leaves no container" 0 "$(ours)"

# SIGKILL of the run shell only: the docker CLI child keeps the lock.
"$E" "${SLOW[@]}" -Dprobe.sleepSeconds=25 test > "$O/kill.out" 2>&1 & R=$!
wait_container
kill -KILL "$R"; wait "$R" 2>/dev/null
"$E" clean --stale > "$O/stale1.out" 2>&1
check "clean --stale keeps container of live child" 1 "$(ours)"
grep -q 'reap: keep .*alive' "$O/stale1.out" && echo "PASS reaper reported owner alive" || { echo "FAIL reaper output"; fails=$((fails + 1)); }
"$E" run --workspace "$WS" --offline -- test > "$O/second.out" 2>&1
check "second run refused while child holds lock" 75 $?
for i in $(seq 1 120); do [ "$(ours)" -eq 0 ] && break; sleep 1; done
check "container gone after child finished" 0 "$(ours)"
"$E" run --workspace "$WS" --offline -- test > "$O/next.out" 2>&1
check "next run after child exit" 0 $?

# SIGKILL of the whole process group: container orphaned, lock released.
"$E" "${SLOW[@]}" -Dprobe.sleepSeconds=60 test > "$O/group.out" 2>&1 & R=$!
wait_container
kill -KILL -- "-$R"; wait "$R" 2>/dev/null; sleep 1
check "orphaned container still running" 1 "$(docker ps -q --filter "label=lab.mvn-shared.instance=$INSTANCE" | wc -l | tr -d ' ')"
"$E" clean --stale > "$O/stale2.out" 2>&1; check "clean --stale exit" 0 $?
check "orphan removed" 0 "$(ours)"
grep -q 'reap: removed .*gone (lock free)' "$O/stale2.out" && echo "PASS reaper reported lock free" || { echo "FAIL reaper output"; fails=$((fails + 1)); }

# Same again, but the next run on the workspace removes the orphan itself.
"$E" "${SLOW[@]}" -Dprobe.sleepSeconds=60 test > "$O/group2.out" 2>&1 & R=$!
wait_container
kill -KILL -- "-$R"; wait "$R" 2>/dev/null; sleep 1
"$E" run --workspace "$WS" --offline -- test > "$O/reap-next.out" 2>&1
check "next run after orphan" 0 $?
grep -q 'reap: removed .*owner gone (lock now held by token' "$O/reap-next.out" && echo "PASS next run removed the orphan first" || { echo "FAIL next run did not reap"; fails=$((fails + 1)); }
check "no container left" 0 "$(ours)"

check "foreign container untouched" 1 "$(docker ps -q --filter "name=^$FOREIGN$" | wc -l | tr -d ' ')"
for f in stale1 stale2; do sed "s/^/  $f: /" "$O/$f.out"; done
echo "orphan test: $fails failure(s)"
[ "$fails" -eq 0 ]
