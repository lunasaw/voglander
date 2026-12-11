"""Consumer process has public key and signed fixtures only."""
from json import loads, dumps
import os
from pathlib import Path
from catalog import Policy, inspect

base = Path("/fixtures")
p = loads((base/"fixture-public.json").read_bytes())

def call(fd, scenario):
    return inspect(fd,Policy(True,bytes.fromhex(p["public"]),p["pins"][scenario],p["epoch"]))

expected = {"valid":"AVAILABLE","bad-sig":"REJECTED","bad-pin":"REJECTED","stale-epoch":"REJECTED",
            "extra-location":"REJECTED","wrong-version":"REJECTED","oversize":"REJECTED",
            "missing-zip":"ABSENT","symlink":"REJECTED","replaced-zip":"REJECTED","bad-sbom":"REJECTED",
            "bad-manifest":"REJECTED"}
for case,result in expected.items():
    fd = os.open(base/case,os.O_DIRECTORY|os.O_NOFOLLOW|os.O_RDONLY)
    try:
        data = call(fd,case)
    finally:
        os.close(fd)
    assert data["status"] == result,(case,data)
    if case=="valid":
        assert [x["artifactCount"] for x in data["entries"]]==[26,26]
    print(dumps({"case":case,**data},sort_keys=True))
assert inspect(None)=={"status":"ABSENT","reason":"DISABLED"}
assert call(None,"valid")=={"status":"ABSENT","reason":"NOT_PROVISIONED"}
fd = os.open("/tmp",os.O_DIRECTORY|os.O_NOFOLLOW|os.O_RDONLY)
try:
    assert call(fd,"valid")=={"status":"REJECTED","reason":"INDEX_UNTRUSTED"}
finally:
    os.close(fd)
print(dumps({"case":"disabled/absent-mount/writable-mount","pass":True},sort_keys=True))
