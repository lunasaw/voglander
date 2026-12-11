"""Generate local test signatures with a disposable key, never production approval."""
from copy import deepcopy
from hashlib import sha256
import json
import os
from pathlib import Path
import subprocess
from tempfile import TemporaryDirectory

HERE = Path(__file__).resolve().parent
PARENT = HERE.parent
TARGET = HERE/"fixtures"
TARGET.mkdir(mode=0o755)

def encoded(x):
    return json.dumps(x,sort_keys=True,separators=(",",":")).encode()

def sha(x):
    return sha256(x).hexdigest()

def tool(*args):
    return subprocess.check_output(["openssl", *map(str,args)], stderr=subprocess.DEVNULL)

sizes = {x["id"]:x for x in map(json.loads,(PARENT/"size-proof/sizes.jsonl").read_text().splitlines())}
manifest = json.loads((PARENT/"bundle-outputs.json").read_text())
deps = json.loads((PARENT/"dependency-licenses.json").read_text())
entries = []
artifacts = {}
for row in sorted(manifest,key=lambda x:x["id"]):
    measured = sizes[row["id"]]
    hint = (PARENT/"size-proof/inputs")/(row["artifact"].removesuffix(".zip")+"-deflate.zip")
    sbom = encoded({"modelSha256":measured["modelSha256"],"syntheticOnly":True,"dependencies":deps})
    sbom_hash = sha(sbom)
    item = dict(id=row["id"],detector=row["detector"],version=row["version"],zipSha256=measured["compressedSha256"],
                bytes=measured["compressed"],manifestSha256=row["manifestSha256"],modelSha256=measured["modelSha256"],
                sbomSha256=sbom_hash,profile=row["profile"],platform="linux/arm64")
    entries.append(item)
    artifacts[item["zipSha256"]] = (hint,sbom)

index = dict(schema=1,purpose="voglander-synthetic-preload-only",epoch=7,entries=entries)
pins = {}
with TemporaryDirectory(prefix="official-sample-test-only-") as temp:
    key = Path(temp)/"key"
    msg = Path(temp)/"msg"
    tool("genpkey","-algorithm","ED25519","-out",key)
    pub = tool("pkey","-in",key,"-pubout","-outform","DER")
    assert pub.startswith(bytes.fromhex("302a300506032b6570032100")) and len(pub)==44
    for mode in ("valid","bad-sig","bad-pin","stale-epoch","extra-location","wrong-version","oversize",
                 "missing-zip","symlink","replaced-zip","bad-sbom","bad-manifest"):
        d = TARGET/mode
        d.mkdir(mode=0o755)
        cat = deepcopy(index)
        f = cat["entries"][0]
        if mode == "stale-epoch": cat["epoch"] -= 1
        if mode == "extra-location": f["path"] = "/not-an-input"
        if mode == "wrong-version": f["version"] = "0.1.1"
        if mode == "oversize": f["bytes"] = 96*1024**2 + 1
        if mode == "bad-manifest": f["manifestSha256"] = "0"*64
        raw = encoded(cat)
        msg.write_bytes(raw)
        sig = tool("pkeyutl","-sign","-rawin","-inkey",key,"-in",msg)
        if mode == "bad-sig":
            sig = bytes([sig[0]^1])+sig[1:]
        (d/"catalog.json").write_bytes(raw)
        (d/"catalog.ed25519").write_bytes(sig)
        pins[mode] = "0"*64 if mode == "bad-pin" else sha(raw)
        if mode in ("bad-sig","bad-pin","stale-epoch","extra-location","wrong-version","oversize"):
            continue
        for slot,row in enumerate(cat["entries"]):
            hint,sbom = artifacts[row["zipSha256"]]
            z = d/(row["zipSha256"]+".zip")
            bond = d/(row["sbomSha256"]+".json")
            if slot==0 and mode=="symlink":
                z.symlink_to("../valid/"+z.name)
            elif slot==0 and mode=="replaced-zip":
                with z.open("wb") as f:
                    f.truncate(row["bytes"])
            elif slot!=0 or mode!="missing-zip":
                os.link(hint,z)
            bond.write_bytes(b"changed" if slot==0 and mode=="bad-sbom" else sbom)
(TARGET/"fixture-public.json").write_bytes(encoded(dict(public=pub[-32:].hex(),pins=pins,epoch=7)))
