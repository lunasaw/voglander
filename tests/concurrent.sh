#!/bin/bash
# One warm publishes a new generation while two Git worktrees build offline.
# Checks: each reader cloned exactly one published generation and its copy
# matched that generation's manifest; tests pass; published generations are
# byte-identical before and after; private installs stay private.
set -uo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"; cd "$ROOT"
E=bin/mvn-shared; O=tests/out; mkdir -p "$O"
T=(-pl voglander-repository -am -Dtest=CascadeInviteTicketStoreTest -Dsurefire.failIfNoSpecifiedTests=false)
snap() { find store/generations -type f -exec shasum -a 256 {} + | sort; }
snap > "$O/gens-before.sha"
pre_staging="$(ls store/staging)"
cur_before="$(readlink store/current)"

$E warm --from-current --workspace _warm-sip --source ./src/sip-sdk-probe -- dependency:resolve > "$O/conc-warm.out" 2>&1 & W=$!
until [ -n "$(comm -13 <(echo "$pre_staging") <(ls store/staging))" ]; do sleep 0.5; done
echo "warm staging appeared: $(comm -13 <(echo "$pre_staging") <(ls store/staging))"
$E run --workspace wt-a --source ./src/wt-a --sync --offline --force-reseed -- "${T[@]}" test > "$O/conc-a.out" 2>&1 & A=$!
$E run --workspace wt-b --source ./src/wt-b --sync --offline --force-reseed -- "${T[@]}" test > "$O/conc-b.out" 2>&1 & B=$!
wait $A; ra=$?; wait $B; rb=$?; wait $W; rw=$?
echo "rc: wt-a=$ra wt-b=$rb warm=$rw"
for f in a b; do grep -E 'verify\[copy\]|Tests run: 2,|^workspace=' "$O/conc-$f.out" | tail -3; done
grep -E 'verify\[sealed\]|^published' "$O/conc-warm.out" | tail -2
echo "current: $cur_before -> $(readlink store/current); previous: $(readlink store/previous)"

# Old generations untouched by readers and by the concurrent publish.
snap | grep -F -f <(awk '{print $2}' "$O/gens-before.sha") | diff -q - "$O/gens-before.sha" >/dev/null \
    && echo "OK published generations byte-identical" || echo "FAIL generation content changed"

# Private install stays in the workspace clone.
$E run --workspace wt-a -- -pl voglander-repository -am -DskipTests -Dgpg.skip=true install > "$O/install-a.out" 2>&1
echo "install wt-a rc=$?"
echo "voglander artifacts in wt-a private repo: $(find work/wt-a/m2repo/io/github/lunasaw -path '*voglander*' -name '*SNAPSHOT*.jar' 2>/dev/null | wc -l | tr -d ' ')"
echo "voglander artifacts in wt-b private repo: $(find work/wt-b/m2repo/io/github/lunasaw -path '*voglander*' -name '*SNAPSHOT*' 2>/dev/null | wc -l | tr -d ' ')"
echo "SNAPSHOT files in any generation: $(find store/generations -name '*SNAPSHOT*' | wc -l | tr -d ' ')"
for g in store/generations/g*; do $E verify --generation "$(basename "$g")"; done
echo "target sentinels: a=$(ls src/wt-a/*/target 2>/dev/null | wc -l | tr -d ' ') (worktree untouched, builds in work/)"
