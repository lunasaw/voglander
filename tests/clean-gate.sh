#!/bin/bash
# Workspace lock against `clean --workspace`.
#
#   run holds the workspace lock -> clean refuses with 75 and changes nothing:
#                                   workspace, payload, logs and lock survive
#   the lock is held by another workspace -> that workspace is unaffected
#   the lock is released         -> clean empties workspace payload and removes its logs
#   the lock file itself         -> outside the workspace and never unlinked,
#                                   so a restart cannot observe a split lock
#   an old-version run           -> its in-tree lock is still honoured
#
# The holder acquires the same kernel lock `run` takes, so no image or store is
# needed and nothing outside this checkout is touched.
set -uo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"; cd "$ROOT"
E="$ROOT/bin/mvn-shared"; G=(python3 -I "$ROOT/lib/genstore.py")
WORK="$ROOT/work"; LOGS="$ROOT/logs"
TAG="$$-$(date -u '+%H%M%S')"
A="probe-gate-a-$TAG"; B="probe-gate-b-$TAG"; C="probe-gate-c-$TAG"; OLD="probe-gate-old-$TAG"
HELD=""
fails=0
check() {
    if [ "$2" = "$3" ]; then echo "PASS $1 ($3)"; else echo "FAIL $1 (expected $2, got $3)"; fails=$((fails + 1)); fi
}
ino() { python3 -I -c 'import os,sys; print(os.stat(sys.argv[1]).st_ino)' "$1"; }
release() { [ -n "$HELD" ] || return 0; kill "$HELD" 2>/dev/null; wait "$HELD" 2>/dev/null; HELD=""; }
cleanup() {
    release
    for w in "$A" "$B" "$C" "$OLD"; do rm -rf "$WORK/$w"; done
    rm -f "$LOGS/$A"*.log "$LOGS/$B"*.log "$LOGS/$C"*.log "$LOGS/$OLD"*.log "$LOGS/probe-gate-other-$TAG.log"
    rm -f /tmp/probe-gate-*-"$TAG".out
    rm -f "$WORK/.locks/$A.lock" "$WORK/.locks/$B.lock" "$WORK/.locks/$C.lock" "$WORK/.locks/$OLD.lock"
}
trap cleanup EXIT

seed() { mkdir -p "$WORK/$1/src" "$WORK/$1/m2repo" "$WORK/$1/tmp" "$LOGS"; printf 'seed\n' > "$WORK/$1/src/pom.xml"; }
hold() { # lock role -> pid in HELD
    "${G[@]}" lock-exec --lock "$1" --role "$2" -- sleep 120 >/dev/null 2>&1 & HELD=$!
    local i
    for i in $(seq 1 100); do grep -q "\"role\": \"$2\"" "$1" 2>/dev/null && return 0; sleep 0.1; done
    echo "FAIL could not hold $1 as $2"; fails=$((fails + 1)); return 1
}

# The documented lock location: beside the workspaces, not inside one.
mkdir -p "$WORK/.locks"
LOCK_A="$WORK/.locks/$A.lock"; LOCK_B="$WORK/.locks/$B.lock"; LOCK_C="$WORK/.locks/$C.lock"

# --- a run in progress protects its workspace ---------------------------------
seed "$A"; printf 'keep\n' > "$LOGS/$A-20260101T000000Z.log"
printf 'other\n' > "$LOGS/probe-gate-other-$TAG.log"
hold "$LOCK_A" "run:$A" || exit 1
ino_before="$(ino "$LOCK_A")"
"$E" clean --workspace "$A" > "/tmp/probe-gate-a-$TAG.out" 2>&1
check "clean of a running workspace is busy" 75 $?
[ -d "$WORK/$A" ] && echo "PASS busy clean left the workspace" || { echo "FAIL busy clean removed the workspace"; fails=$((fails + 1)); }
[ -f "$WORK/$A/src/pom.xml" ] && echo "PASS busy clean left the source tree" || { echo "FAIL busy clean removed the source tree"; fails=$((fails + 1)); }
[ -f "$LOGS/$A-20260101T000000Z.log" ] && echo "PASS busy clean left the log" || { echo "FAIL busy clean removed the log"; fails=$((fails + 1)); }
[ "$(ino "$LOCK_A")" = "$ino_before" ] && echo "PASS busy clean left the lock inode" || { echo "FAIL busy clean replaced the lock"; fails=$((fails + 1)); }
grep -qi 'busy' "/tmp/probe-gate-a-$TAG.out" && echo "PASS busy clean said so" || { echo "FAIL busy clean was silent: $(cat "/tmp/probe-gate-a-$TAG.out")"; fails=$((fails + 1)); }
# The holder still owns the lock, so a restart is refused rather than split.
"${G[@]}" lock-exec --lock "$LOCK_A" --role "restart:$A" --timeout 0 -- true >/dev/null 2>&1
check "restart while the holder is alive is refused" 75 $?

# --- another workspace is not affected ----------------------------------------
seed "$B"
mkdir -p "$WORK/$B/src/subdir"; touch "$WORK/$B/.seeded-generation"
ln -s "$WORK/$A" "$WORK/$B/src/subdir/foreign"
printf 'other workspace log
' > "$LOGS/$B-other-20260101T000000Z.log"
inodes() { for d in "$WORK/$1" "$WORK/$1/"{src,m2repo,tmp}; do ino "$d" 2>/dev/null || echo missing; done; }
before_b="$(inodes "$B")"
"$E" clean --workspace "$B" > "/tmp/probe-gate-b-$TAG.out" 2>&1
check "clean of an idle workspace" 0 $?
check "idle workspace and three bind inodes preserved" "$before_b" "$(inodes "$B")"
check "empty after cleanup (three empty mount directories)" 3 "$(find "$WORK/$B" -mindepth 1 -print | wc -l | tr -d ' ')"
test -f "$LOGS/$B-other-20260101T000000Z.log"; check "prefixed but unrelated workspace log kept" 0 $?
rm -f "$LOGS/$B-other-20260101T000000Z.log"
[ -f "$WORK/$A/src/pom.xml" ] && echo "PASS the other running workspace is untouched" || { echo "FAIL the running workspace was touched"; fails=$((fails + 1)); }

# --- the lock path survives the workspace it guards ---------------------------
ino_a2="$(ino "$LOCK_A")"
[ "$ino_a2" = "$ino_before" ] && echo "PASS unrelated clean did not replace the lock" || { echo "FAIL lock inode moved"; fails=$((fails + 1)); }

release
before_a="$(inodes "$A")"
"$E" clean --workspace "$A" > "/tmp/probe-gate-a2-$TAG.out" 2>&1
check "clean after the holder exits" 0 $?
check "released clean preserved all bind directories" "$before_a" "$(inodes "$A")"
test ! -e "$WORK/$A/src/pom.xml"; check "released clean removed source" 0 $?
[ -e "$LOGS/$A-20260101T000000Z.log" ] && { echo "FAIL released clean kept the workspace log"; fails=$((fails + 1)); } || echo "PASS released clean removed the workspace log"
[ -f "$LOGS/probe-gate-other-$TAG.log" ] && echo "PASS unrelated log kept" || { echo "FAIL unrelated log removed"; fails=$((fails + 1)); }
[ -f "$LOCK_A" ] && echo "PASS lock file outlived the workspace" || { echo "FAIL lock file was removed"; fails=$((fails + 1)); }
[ "$(ino "$LOCK_A")" = "$ino_before" ] && echo "PASS lock inode unchanged across clean" || { echo "FAIL clean replaced the lock inode"; fails=$((fails + 1)); }

# A restart after clean takes the very same lock file, so the clean and the
# restart can never end up on two different locks.
hold "$LOCK_A" "run:$A-restart" || exit 1
[ "$(ino "$LOCK_A")" = "$ino_before" ] && echo "PASS restart after clean took the same lock file" || { echo "FAIL restart took a new lock file"; fails=$((fails + 1)); }
release

# --- an old-version run is still protected ------------------------------------
seed "$OLD"; mkdir -p "$WORK/$OLD"
"${G[@]}" lock-exec --lock "$WORK/$OLD/.run.lock" --role "run:$OLD-legacy" -- sleep 120 >/dev/null 2>&1 & HELD=$!
for i in $(seq 1 100); do grep -q "run:$OLD-legacy" "$WORK/$OLD/.run.lock" 2>/dev/null && break; sleep 0.1; done
"$E" clean --workspace "$OLD" > "/tmp/probe-gate-old-$TAG.out" 2>&1
check "clean refuses a legacy in-tree lock" 75 $?
[ -f "$WORK/$OLD/src/pom.xml" ] && echo "PASS legacy workspace kept" || { echo "FAIL legacy workspace removed"; fails=$((fails + 1)); }
release
legacy_ino="$(ino "$WORK/$OLD/.run.lock")"
"$E" clean --workspace "$OLD" >/dev/null
check "clean after legacy owner exits" 0 $?
check "legacy inode kept to prevent split lock" "$legacy_ino" "$(ino "$WORK/$OLD/.run.lock")"
test ! -e "$WORK/$OLD/src/pom.xml"; check "legacy payload removed" 0 $?

# A bind-root symlink is rejected before any payload or logs change.
seed "$C"
rmdir "$WORK/$C/m2repo"; ln -s "$WORK/$A/src" "$WORK/$C/m2repo"
"$E" clean --workspace "$C" >/dev/null 2>&1
check "redirected bind root rejected" 1 $?
test -f "$WORK/$C/src/pom.xml"; check "preflight left all payload intact" 0 $?
rm -rf "$WORK/$C" # disposable test seed only; no container mounted it

# --- published state is never a target ---------------------------------------
"$E" clean --workspace "$C" > "/tmp/probe-gate-c-$TAG.out" 2>&1
check "clean of an absent workspace" 0 $?
[ -f "$ROOT/store/current/MANIFEST.tsv" ] && echo "PASS published generation untouched" || { echo "FAIL published generation touched"; fails=$((fails + 1)); }

for f in a a2 b old c; do sed "s/^/  $f: /" "/tmp/probe-gate-$f-$TAG.out" 2>/dev/null; done
echo "clean gate test: $fails failure(s)"
[ "$fails" -eq 0 ]
