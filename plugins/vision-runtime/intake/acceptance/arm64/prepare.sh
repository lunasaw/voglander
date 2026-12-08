#!/bin/bash
set -euo pipefail
: "${FIXTURE_DIR:?new disposable fixture directory required}"
: "${VOG_REPOSITORY:?local Voglander Git repository required}"
D=$(cd "$FIXTURE_DIR" && pwd)
S=$(cd "$(dirname "$0")" && pwd)
test -z "$(ls -A "$D")"
A=5a715f775ec584343815ad2e16442c7936058917
P=792aba156c396b8dd689235f21bf4edfab154dfa
J=voglander-web/src/main/java/io/github/lunasaw/voglander/web/api/vision/plugin
mkdir -p "$D"/{java,python,python/intake,python/schemas,python/tests,validator-wheelhouse,broker-wheelhouse}
for src in VisionPluginRegistry VisionPluginStore intake/VisionPluginIntake intake/VisionPluginValidatorTransport; do
    git -C "$VOG_REPOSITORY" show "$A:$J/$src.java" > "$D/java/${src##*/}.java"
done
for src in artifact_validation.py schemas/manifest.schema.json schemas/job.schema.json schemas/event.schema.json tests/test_artifact_validation.py; do
    git -C "$VOG_REPOSITORY" show "$P:plugins/vision-runtime/$src" > "$D/python/$src"
done
for src in uds_broker.py broker_wire.py receipt_projection.py validator_child.py; do
    git -C "$VOG_REPOSITORY" show "$A:plugins/vision-runtime/intake/$src" > "$D/python/intake/$src"
done
git -C "$VOG_REPOSITORY" show "$A:sql/migration/sqlite/1.0.26-vision-plugin-intake.sql" > "$D/java/intake.sql"
cp "$S/BrokerageWireE2E.java" "$D/java/"
cp "$S/fixture_broker.py" "$S/fixture_validator.py" "$D/python/"
cp "$S/validator.lock" "$D/validator-wheelhouse/requirements.lock"
cp "$S/broker.lock" "$D/broker-wheelhouse/requirements.lock"
