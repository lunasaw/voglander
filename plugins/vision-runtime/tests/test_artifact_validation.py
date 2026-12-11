import hashlib, io, json, pathlib, sys, tempfile, unittest, zipfile, stat
sys.path.insert(0,str(pathlib.Path(__file__).resolve().parents[1]))
from artifact_validation import validate_bundle, validate_event, validate_job, BundleError, Limits

def fixture():
    p="runtime/cpu/"
    profile=dict(id="cpu",condaSubdir="linux-64",platform="linux/amd64",accelerator="cpu",baseProfile="py311-cpu")
    for k,v in dict(environment="environment.yml",condaLock="conda-lock.yml",explicitLocal="explicit-local.txt",pipLock="pip.lock",artifactIndex="artifacts.json",condaPackages="conda-pkgs",wheelhouse="wheelhouse").items():
        profile[k]=p+v
    pkg=profile['condaPackages']+"/python.conda"
    files={"app/main.py":b"raise RuntimeError('must not run')","app/test.py":b"raise RuntimeError('must not run')","samples/a.mp4":b"a","samples/b.mp4":b"b","samples/e.json":b"{}", "schemas/params.json":b'{"type":"object","additionalProperties":false}', "models/a.onnx":b"model",pkg:b"test-only"}
    for k,v in dict(environment=b"dependencies: [python=3.11]",condaLock=json.dumps(dict(version=1,packages=[dict(path=pkg,sha256=sha(files[pkg]))])).encode(),pipLock=b"",explicitLocal=("@EXPLICIT\n"+pkg+"\n").encode(),artifactIndex=json.dumps([dict(path=pkg,sha256=sha(files[pkg]))]).encode()).items():
        files[profile[k]]=v
    m=dict(apiVersion="vision.v1",id="com.example.test",version="1.0.0",entrypoint="app.main",detectors=[dict(id="fixture.test",label="Fixture",paramsSchema="schemas/params.json")],runtimes=[profile],assets=[dict(path="models/a.onnx",sha256=sha(files["models/a.onnx"]))],selfTest=dict(entrypoint="app.test",positive="samples/a.mp4",negative="samples/b.mp4",expected="samples/e.json"))
    return files,m

def sha(data):
    return hashlib.sha256(data).hexdigest()

def payload(f,m,extra=None,corrupt=None):
    f=dict(f,**{"plugin.yaml":json.dumps(m).encode()})
    checks="".join(f"{sha(v)}  {k}\n" for k,v in f.items())
    out=io.BytesIO()
    with zipfile.ZipFile(out,"w") as z:
        for k,v in f.items(): z.writestr(k,b"bad" if k==corrupt else v)
        z.writestr("checksums.sha256",checks)
        if extra: z.writestr(*extra)
    return out.getvalue()

class Contract(unittest.TestCase):
    def verify(self, f, m, extra=None, corrupt=None, **kwargs):
        data=payload(f,m,extra,corrupt)
        with tempfile.TemporaryDirectory() as d:
            p=pathlib.Path(d,"fixture.zip")
            p.write_bytes(data)
            out=validate_bundle(p,**kwargs)
        self.assertEqual(out.sha256,sha(data))
        return out
    def test_success_is_static_not_execution(self):
        f,m=fixture()
        out=self.verify(f,m)
        self.assertEqual(out.manifest,m)
        self.assertEqual(len(out.profile_artifacts["cpu"]),1)
    def test_zip_bad_members(self):
        f,m=fixture()
        bad=["../escape","/absolute","C:/root/file","C:\\root\\file","a\\b","APP/other.py","app","unexpected.py","Ａpp/main.py","app/ﬁxture.py"]
        for kind in [stat.S_IFIFO,stat.S_IFCHR,stat.S_IFLNK]:
            i=zipfile.ZipInfo(f"special-{kind}");i.create_system=3;i.external_attr=(kind|0o600)<<16;bad.append(i)
        i=zipfile.ZipInfo("link-extra");i.extra=b"\x75\x6e\x00\x00";bad.append(i)
        for i in bad:
            with self.subTest(i=i),self.assertRaises(BundleError): self.verify(f,m,(i,b"x"))
    def test_hash_limit_and_every_profile_file(self):
        f,m=fixture()
        with self.assertRaises(BundleError): self.verify(f,m,corrupt="models/a.onnx")
        with self.assertRaises(BundleError): self.verify(f,m,limits=Limits(max_total=20))
        for k in ["environment","condaLock","explicitLocal","pipLock","artifactIndex"]:
            g=dict(f);g.pop(m["runtimes"][0][k])
            with self.subTest(k=k),self.assertRaises(BundleError): self.verify(g,m)
    def test_no_network_or_pip_subcommand(self):
        for k,v in [("environment",b"channels: [https://evil.invalid]"),("environment",b"dependencies: [{pip: [x]}]"),("pipLock",b"--index-url https://evil.invalid"),("explicitLocal",b"@EXPLICIT\nfile:///tmp/plugin.conda"),("condaLock",b"url: https://evil.invalid")]:
            f,m=fixture();f[m["runtimes"][0][k]]=v
            with self.subTest(k=k),self.assertRaises(BundleError): self.verify(f,m)
    def test_reject_crc_corruption(self):
        f, m = fixture()
        corrupted = bytearray(payload(f, m))
        with zipfile.ZipFile(io.BytesIO(corrupted)) as archive:
            info = archive.getinfo("models/a.onnx")
        # ZIP_STORED fixture: alter just the local data, not the central CRC.
        local_payload = info.header_offset + 30 + len(info.filename)
        corrupted[local_payload] ^= 1
        with tempfile.TemporaryDirectory() as d:
            path = pathlib.Path(d, "fixture.zip")
            path.write_bytes(corrupted)
            with self.assertRaises(BundleError) as error:
                validate_bundle(path)
        self.assertIsInstance(error.exception.__cause__, zipfile.BadZipFile)

    def test_rejects_bundle_install_hooks_even_if_checksummed(self):
        for name in ("install.sh", "app/install.sh", "Dockerfile", "etc/conda/activate.d/install.sh"):
            f, m = fixture()
            f[name] = b"exit 99"
            with self.subTest(name=name), self.assertRaises(BundleError):
                self.verify(f, m)

    def test_rejects_hooks_even_if_declared_as_assets_or_samples(self):
        for item in ("install.sh", "app/install.py", "app/Dockerfile", "etc/conda/activate.d/payload.txt",
                     "models/arbitrary.txt", "samples/positive.sh"):
            f, m = fixture()
            f[item] = b"exit 99"
            m["assets"].append(dict(path=item,sha256=sha(f[item])))
            with self.subTest(item=item), self.assertRaises(BundleError):
                self.verify(f,m)
        f, m = fixture()
        f["app/install.py"] = b"print('hook')"
        m["selfTest"]["entrypoint"]="app.install"
        with self.assertRaises(BundleError):
            self.verify(f,m)
        f,m=fixture()
        f["samples/arbitrary.txt"]=b"bogus"
        m["selfTest"]["positive"]="samples/arbitrary.txt"
        with self.assertRaises(BundleError):
            self.verify(f,m)

    def test_offline_conda_lock_must_match_projected_packages(self):
        for replacement in ({"version":1}, {"version":1,"packages":[]},
                            {"version":2}, {"version":1,"packages":[{"path":"other","sha256":"a"*64}]}):
            f,m=fixture()
            f[m["runtimes"][0]["condaLock"]]=json.dumps(replacement).encode()
            with self.subTest(replacement=replacement),self.assertRaises(BundleError):
                self.verify(f,m)
        f,m=fixture()
        path=m["runtimes"][0]["condaLock"]
        lock=json.loads(f[path]);lock["packages"][0]["sha256"]="a"*64
        f[path]=json.dumps(lock).encode()
        with self.assertRaises(BundleError):
            self.verify(f,m)
        f,m=fixture()
        path=m["runtimes"][0]["condaLock"]
        lock=json.loads(f[path]);lock["packages"]*=2
        f[path]=json.dumps(lock).encode()
        with self.assertRaises(BundleError):
            self.verify(f,m)

    def test_job_and_events(self):
        job=dict(apiVersion="vision.v1",taskId="t1",executionId="e1",attemptFence=1,detector="fixture.test",source=dict(deviceId="d1",channelId="c1",leaseRef="l1"),runtime=dict(profile="cpu",accelerator="cpu"),params={},localEvents="http://127.0.0.1:7761/v1/events")
        validate_job(job)
        with self.assertRaises(BundleError): validate_job(dict(job,localEvents="http://evil.invalid"))
        e=dict(specversion="1.0",id="obs1",type="voglander.vision.detected.v1",source="urn:voglander:execution:e1",time="2026-12-08T00:00:00Z",data=dict(detectionType="fixture.test",confidence=.8))
        validate_event(e,execution_id="e1",detector="fixture.test")
        with self.assertRaises(BundleError): validate_event(e,execution_id="other",detector="fixture.test")
        e["data"]["evidenceUrl"]="http://evil.invalid"
        with self.assertRaises(BundleError): validate_event(e,execution_id="e1",detector="fixture.test")
