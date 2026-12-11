"""Measure unchanged validated ZIP bytes and test that external references fail closed."""
import argparse
import hashlib
import json
from pathlib import Path
from zipfile import ZipFile, ZipInfo, ZIP_DEFLATED

p = argparse.ArgumentParser(description=__doc__)
p.add_argument("source",type=Path)
p.add_argument("output",type=Path)
args = p.parse_args()

def sha(data):
    return hashlib.sha256(data).hexdigest()

def emit(items, path):
    with ZipFile(path, "x", allowZip64=False) as output:
        for name, data in sorted(items.items()):
            entry = ZipInfo(name,(1980,1,1,0,0,0))
            entry.create_system = 3
            entry.external_attr = 0o100444<<16
            output.writestr(entry,data,compress_type=ZIP_DEFLATED,compresslevel=9)

def lock(listing):
    return "".join(f"{sha(data)}  {name}\n" for name,data in sorted(listing.items()) if name!="checksums.sha256").encode()

args.output.mkdir(mode=0o700)
for source in sorted(args.source.glob("*.zip")):
    with ZipFile(source) as old:
        items = {name:old.read(name) for name in old.namelist()}
    assert lock(items) == items["checksums.sha256"]
    compressed = args.output/(source.stem+"-deflate.zip")
    emit(items, compressed)
    with ZipFile(compressed) as new:
        assert all(new.read(name)==data for name,data in items.items())
    manifest = json.loads(items["plugin.yaml"])
    path = next(name for name in items if name.endswith(".whl"))
    omitted = dict(items)
    omitted.pop(path)
    omitted["checksums.sha256"] = lock(omitted)
    emit(omitted,args.output/(source.stem+"-missing-wheel.zip"))
    projection = dict(items)
    manifest["runtimes"][0]["artifactRef"] = "platform:reviewed-dependency-pool"
    projection["plugin.yaml"] = (json.dumps(manifest,sort_keys=True)+"\n").encode()
    projection["checksums.sha256"] = lock(projection)
    emit(projection,args.output/(source.stem+"-external-ref.zip"))
    by_role = {"conda":0,"wheel":0,"model":0,"other":0}
    with ZipFile(compressed) as new:
        for entry in new.infolist():
            name=entry.filename
            k = "conda" if "/conda-pkgs/" in name else "wheel" if name.endswith(".whl") else "model" if name.endswith(".onnx") else "other"
            by_role[k] += entry.compress_size
    print(json.dumps(dict(id=manifest["id"],old=source.stat().st_size,compressed=compressed.stat().st_size,
                   compressedSha256=sha(compressed.read_bytes()),modelSha256=sha(items["models/detector.onnx"]),
                   over64MiB=compressed.stat().st_size-64*1024**2,byRole=by_role),sort_keys=True))
