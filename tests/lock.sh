#!/bin/bash
# Writer lock semantics on a private temporary lock file (no store is touched).
#   free lock          -> the command runs, its exit code is returned
#   held lock          -> lock-exec gives up with 75 after the timeout
#   missing command    -> 127, never mistaken for a busy lock
#   SIGKILL of holder  -> the kernel releases the lock, the next writer runs
#   stale token        -> refused once someone else owns the lock
# Commands are resolved through PATH (`true`, `sh`, `sleep`), so the test does
# not depend on where a platform installs them.
set -uo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"; G=(python3 -I "$ROOT/lib/genstore.py")
TMP="$(mktemp -d "${TMPDIR:-/tmp}/mvn-shared-lock.XXXXXX")"; L="$TMP/test.lock"
H=""; H2=""
cleanup() { for p in $H $H2; do kill "$p" 2>/dev/null; wait "$p" 2>/dev/null; done; rm -rf "$TMP"; }
trap cleanup EXIT
fails=0
check() { # name expected actual
    if [ "$2" = "$3" ]; then echo "PASS $1 (rc=$3)"; else echo "FAIL $1 (expected $2, got $3)"; fails=$((fails + 1)); fi
}
lx() { "${G[@]}" lock-exec --lock "$L" "$@"; }

lx --role free --timeout 0 -- true;                  check "free lock runs command" 0 $?
lx --role free-rc --timeout 0 -- sh -c 'exit 7';     check "free lock returns command exit code" 7 $?
lx --role missing --timeout 0 -- no-such-command-mvn-shared 2>/dev/null
check "missing command is not a timeout" 127 $?

# Started directly (not through the shell function) so that $! is the process
# that holds the lock: lock-exec execs into `sleep` and keeps the pid.
"${G[@]}" lock-exec --lock "$L" --role holder -- sleep 30 & H=$!
until grep -q '"role": "holder"' "$L" 2>/dev/null; do sleep 0.2; done
start=$(date +%s)
lx --role contender --timeout 2 -- true >/dev/null 2>&1; rc=$?
check "held lock times out" 75 "$rc"
waited=$(( $(date +%s) - start ))
[ "$waited" -ge 2 ] && echo "PASS contender waited ${waited}s" || { echo "FAIL contender returned after ${waited}s"; fails=$((fails + 1)); }
lx --role missing-held --timeout 0 -- no-such-command-mvn-shared >/dev/null 2>&1
check "busy lock is reported before exec is attempted" 75 $?

kill -9 "$H"; wait "$H" 2>/dev/null; H=""
lx --role after-kill --timeout 4 -- sh -c 'test -n "$MVN_SHARED_LOCK_TOKEN"'
check "lock acquired after SIGKILL of holder" 0 $?

# SIGKILL of a parent cannot be caught; a child that inherited the lock keeps
# it, so the next writer must wait instead of taking over.
"${G[@]}" lock-exec --lock "$L" --role parent -- sh -c 'sleep 4 & wait' & P=$!
until grep -q '"role": "parent"' "$L" 2>/dev/null; do sleep 0.2; done
kill -9 "$P"; wait "$P" 2>/dev/null
lx --role while-child-alive --timeout 0 -- true >/dev/null 2>&1
check "orphaned child still holds lock after parent SIGKILL" 75 $?
lx --role after-child-exit --timeout 10 -- true >/dev/null 2>&1
check "next writer runs once the child exits" 0 $?

"${G[@]}" lock-exec --lock "$L" --role owner2 -- sleep 10 & H2=$!
until grep -q '"role": "owner2"' "$L" 2>/dev/null; do sleep 0.2; done
MVN_SHARED_LOCK_TOKEN=stale "${G[@]}" assert-owner --lock "$L" 2>/dev/null
check "stale token is refused" 1 $?

"${G[@]}" lock-state --lock "$TMP/absent.lock" --token x >/dev/null
check "missing lock file is not proof of exit" 3 $?
"${G[@]}" lock-state --lock "$L" --token stale >/dev/null
check "lock held by another token means the old owner exited" 0 $?

echo "lock test: $fails failure(s)"
[ "$fails" -eq 0 ]
