#!/bin/bash
# Writer lock: a second writer waits while the first holds the lock; killing
# the holder (SIGKILL, no cleanup) releases it through the kernel, and the
# owner record names the token of whoever holds it.
set -uo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"; G=(python3 -I "$ROOT/lib/genstore.py"); S="$ROOT/store"
"${G[@]}" lock-exec --store "$S" --role holder -- /bin/sleep 30 & H=$!
sleep 1; echo "owner while held: $("${G[@]}" owner --store "$S")"
"${G[@]}" lock-exec --store "$S" --role contender --timeout 4 -- /bin/true; echo "contender rc=$? (expect 1, timed out)"
kill -9 $H; wait $H 2>/dev/null
"${G[@]}" lock-exec --store "$S" --role after-kill --timeout 4 -- /bin/sh -c 'echo "acquired after SIGKILL, token=$MVN_SHARED_LOCK_TOKEN"'; echo "after-kill rc=$?"
# A process holding a stale token cannot publish once someone else owns the lock.
"${G[@]}" lock-exec --store "$S" --role owner2 -- /bin/sleep 5 & H2=$!; sleep 1
MVN_SHARED_LOCK_TOKEN=stale "${G[@]}" rollback --store "$S"; echo "stale-token rollback rc=$? (expect 1)"
wait $H2
