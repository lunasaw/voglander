import hashlib,json,pathlib,re,tarfile,zipfile,zstandard
root=pathlib.Path("/input")
items=json.loads((root/"upstream-closure.json").read_text())
hooks=[]
names=[]
for item in items:
    p=root/"bundle"/"runtime"/"cpu"/"conda-pkgs"/item["fn"]
    sha=hashlib.sha256()
    with p.open("rb") as f:
        for data in iter(lambda:f.read(1024*1024),b""):sha.update(data)
    assert sha.hexdigest()==item["sha256"]
    names.append(item["name"])
    def review(archive):
        for member in archive:
            name=member.name
            base=pathlib.PurePosixPath(name).name
            if re.search(r"(?:pre-link|post-link|pre-unlink)(?:\.sh|\.bat)?$",base):
                hooks.append((item["name"],"install-hook",name))
            if re.search(r"(?:^|/)etc/conda/(?:activate\.d|deactivate\.d)/[^/]+$",name) or "/etc/conda/activate.d/" in name:
                hooks.append((item["name"],"activation-only",name))
    if p.suffix==".conda":
        with zipfile.ZipFile(p) as z:
            targets=[n for n in z.namelist() if n.endswith(".tar.zst")]
            assert len(targets)==2
            for part in targets:
                with z.open(part) as payload, zstandard.ZstdDecompressor().stream_reader(payload) as stream:
                    with tarfile.open(fileobj=stream,mode="r|") as t: review(t)
    else:
        with tarfile.open(p,mode="r:bz2") as t: review(t)
print(json.dumps({"verifiedPackages":len(names),"packages":names,"hooks":hooks},indent=2))
assert not any(hook[1]=="install-hook" for hook in hooks), "unreviewed Conda install hook"
