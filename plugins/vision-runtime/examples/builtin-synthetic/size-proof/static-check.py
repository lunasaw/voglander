"""Exact upstream verification; never execute ZIP members."""
import json
from pathlib import Path
from artifact_validation import BundleError, Limits, validate_bundle

root = Path("/input/size-proof/inputs")
orig = {}
for p in sorted(Path("/input/bundles").glob("*.zip")):
    orig[p.stem] = validate_bundle(p)
identical_profiles = len({tuple(sorted(x.profile_artifacts["cpu-linux-arm64-fixture"].items()))
                            for x in orig.values()}) == 1
assert identical_profiles and len(orig) == 2

def rejected(path, expected, **kwargs):
    try:
        validate_bundle(path,**kwargs)
    except BundleError as e:
        assert str(e) == expected,(path.name,str(e))
    else:
        raise AssertionError(f"unexpected static acceptance: {path.name}")
for stem, baseline in orig.items():
    path = root/(stem+"-deflate.zip")
    res = validate_bundle(path)
    assert res.files==baseline.files and res.manifest==baseline.manifest
    assert res.profile_artifacts==baseline.profile_artifacts
    rejected(path,"ZIP compressed size outside limits",limits=Limits(max_zip=64*1024**2))
    rejected(root/(stem+"-missing-wheel.zip"),"missing declared artifact")
    rejected(root/(stem+"-external-ref.zip"),"invalid manifest schema")
    print(json.dumps(dict(id=res.manifest["id"],staticDeflate="PASS",memberDigestsUnchanged=True,
       sharedIdenticalArtifacts=len(res.profile_artifacts["cpu-linux-arm64-fixture"]),
       cap64MiB="REJECTED",omittedWheel="REJECTED",unrecognizedExternalRef="REJECTED",
       productionRuntimeExecuted=False),sort_keys=True))
