#!/bin/bash
# Stages a copy of `current`, corrupts one SHA-1 sidecar on disk, and asks the
# publisher to publish it under the writer lock. Expected: refusal, pointer unchanged.
set -uo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"; STORE="$ROOT/store"
id="ginject-$(date -u +%Y%m%dT%H%M%SZ)"
before="$(readlink "$STORE/current")"
stage="$STORE/staging/$id"; mkdir -p "$stage/repository"
cp -c -R "$STORE/current/repository/." "$stage/repository/"; chmod -R u+w "$stage/repository"
victim="$(find "$stage/repository" -name '*.jar.sha1' | sort | head -1)"
echo "corrupting ${victim#$stage/repository/}"
echo 0000000000000000000000000000000000000000 > "$victim"
echo '{}' > "$stage/provenance.json"
python3 -I "$ROOT/lib/genstore.py" lock-exec --store "$STORE" --role inject-test -- \
    python3 -I "$ROOT/lib/genstore.py" publish --store "$STORE" --id "$id" --provenance "$stage/provenance.json"
rc=$?
after="$(readlink "$STORE/current")"
echo "publish_rc=$rc before=$before after=$after"
[ "$rc" -ne 0 ] && [ "$before" = "$after" ] && [ ! -e "$STORE/generations/$id" ] && echo "RESULT: refused, current unchanged" && exit 0
echo "RESULT: UNEXPECTED"; exit 1
