"""Inventory published package licensing metadata (not legal clearance)."""
import argparse
from io import BytesIO
from hashlib import sha256
import json
from pathlib import Path
import subprocess
import tarfile
from zipfile import ZipFile
from email.parser import BytesParser

root = Path(__file__).resolve().parent
ap = argparse.ArgumentParser()
ap.add_argument("archives", type=Path)
ap.add_argument("wheels", type=Path)
args = ap.parse_args()

def info(tar):
    metadata = json.load(tar.extractfile("info/index.json"))
    notices = sorted(n for n in tar.getnames() if n.startswith("info/licenses/"))
    return dict(name=metadata["name"],version=metadata["version"],license=metadata.get("license"),
                licenseFamily=metadata.get("license_family"),embeddedNotices=notices)

out = {"conda":[],"wheels":[]}
for item in json.loads((root/"conda-arm64.json").read_bytes()):
    path = args.archives/item["fn"]
    assert sha256(path.read_bytes()).hexdigest() == item["sha256"]
    if path.suffix == ".conda":
        with ZipFile(path) as z:
            member, = [n for n in z.namelist() if n.startswith("info-") and n.endswith(".tar.zst")]
            stream = subprocess.check_output(["zstd","-d","-c"],input=z.read(member))
            with tarfile.open(fileobj=BytesIO(stream),mode="r:") as t:
                entry = info(t)
    else:
        with tarfile.open(path,mode="r:bz2") as t:
            entry = info(t)
    out["conda"].append(dict(entry,filename=item["fn"],sha256=item["sha256"]))
for _,_,fname,pin in json.loads((root/"aarch64-wheel-lock.json").read_bytes()):
    path = args.wheels/fname
    assert sha256(path.read_bytes()).hexdigest() == pin
    with ZipFile(path) as z:
        filename, = [n for n in z.namelist() if n.endswith(".dist-info/METADATA")]
        info = BytesParser().parsebytes(z.read(filename))
        out["wheels"].append(dict(filename=fname,sha256=pin,license=info.get("License").splitlines()[0] if info.get("License") else None,
            metadataLicenseSha256=sha256(info.get("License", "").encode()).hexdigest(),
            licenseExpression=info.get("License-Expression"),classifiers=info.get_all("Classifier",[]),
            embeddedNotices=[n for n in z.namelist() if "license" in n.lower() or "notice" in n.lower()]))
print(json.dumps(out,sort_keys=True,indent=2))
