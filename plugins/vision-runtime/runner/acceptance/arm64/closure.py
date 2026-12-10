import json, pathlib
from urllib.parse import urlsplit
BASE=pathlib.Path("/opt/conda/conda-meta")
records={}
for p in sorted(BASE.glob("*.json")):
    data=json.loads(p.read_text())
    assert data["name"] not in records
    records[data["name"]]=data
out,seen=[],set()
def visit(name):
    if name in seen or name.startswith("__"): return
    seen.add(name)
    r=records[name]
    for item in r.get("depends",[]):
        visit(item.split()[0])
    url=urlsplit(r["url"])
    assert url.scheme=="https" and url.hostname=="conda.anaconda.org" and url.path.startswith("/conda-forge/")
    assert r["subdir"] in ("linux-aarch64","noarch")
    assert len(r["sha256"])==64 and all(c in "0123456789abcdef" for c in r["sha256"])
    assert r["fn"].endswith((".conda",".tar.bz2"))
    assert "/" not in r["fn"] and ".." not in r["fn"]
    out.append({k:r[k] for k in ("name","version","build","subdir","fn","sha256","url")})
assert records["python"]["version"].startswith("3.12.")
for name in ["python","pip"]: visit(name)
print(json.dumps(out,indent=2))
