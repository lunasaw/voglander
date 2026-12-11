"""Run only the pinned upstream static validator, never a bundled entrypoint."""
import hashlib, json
from pathlib import Path
from zipfile import ZipFile, ZipInfo
from artifact_validation import BundleError, Limits, validate_bundle

root = Path("/input")
inputs = json.loads((root/"bundle-outputs.json").read_bytes())
for item in inputs:
    bundle = root/"bundles"/item["artifact"]
    accepted = validate_bundle(bundle)
    assert accepted.sha256 == item["sha256"]
    assert accepted.manifest["id"] == item["id"]
    assert accepted.manifest["version"] == item["version"]
    assert accepted.files["plugin.yaml"] == item["manifestSha256"]
    assert len(accepted.profile_artifacts[item["profile"]]) == 26
    try:
        validate_bundle(bundle, limits=Limits(max_zip=64*1024**2))
    except BundleError as e:
        assert str(e) == "ZIP compressed size outside limits"
    else:
        raise AssertionError("64 MiB limit was not enforced")
    changed = Path("/tmp")/(bundle.stem+"-changed.zip")
    with ZipFile(bundle) as src, ZipFile(changed, "x") as dest:
        for info in src.infolist():
            blob = src.read(info)
            dest.writestr(info, blob if info.filename != "models/detector.onnx" else b"changed")
    try:
        validate_bundle(changed)
    except BundleError as e:
        assert str(e) == "ZIP member digest mismatch"
    else:
        raise AssertionError("corrupt model was accepted")
    print(json.dumps(dict(id=item["id"],sha256=accepted.sha256,bytes=bundle.stat().st_size,static="PASS",
         corruptedModel="REJECTED",static64MiBLimit="REJECTED",packageCount=26,execution="NOT_RUN",
         publish="NOT_AUTHORIZED"),sort_keys=True))
