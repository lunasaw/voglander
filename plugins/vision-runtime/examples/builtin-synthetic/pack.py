"""Pack only the reviewed synthetic ARM64 candidates; no downloads or execution."""
import argparse
import hashlib
import json
from pathlib import Path
import struct
import zlib
import zipfile

ROOT = Path(__file__).resolve().parent
R = "runtime/arm64/"
ZOO = "48b10fa505aeb51fbd127fc60a5c660040e823b7"
MODELS = {
    "person": (480, "47fd5599d6fa17608f03e0eb0ae230baa6e597d7e8a2c8199fe00abea55a701f",
               "1a7c3f5d43e9b7c70d646066b7920f9635fb84ba6150f4af2011a165fb3b1396",
               "851e2f0d818a157e82d62c7e2c4498ed7dcd9700b0ff6ec5c75478a86019a60b",
               "person_detection_mediapipe", "Apache-2.0", .5),
    "face": (320, "8f2383e4dd3cfbb4553ea8718107fc0423210dc964f9f4280604804ed2552fa4",
             "dfa7436944de5ebbd4f758d19d72bf30069753878c64d71e2e4af62e51a8e5a9",
             "4dee2db915e6efaa2cf9781e9fe729355d2deb7a15c7a0db6f4a8665ef9e4235",
             "face_detection_yunet", "MIT", .6),
}

def sha(b):
    return hashlib.sha256(b).hexdigest()

def js(o):
    return (json.dumps(o, sort_keys=True, ensure_ascii=True, separators=(",", ":")) + "\n").encode()

def checked(p, pin):
    blob = p.read_bytes()
    if sha(blob) != pin:
        raise ValueError(f"unreviewed artifact: {p.name}")
    return blob

def sample_png(bgr, size):
    def chunk(key, data):
        return struct.pack(">I",len(data)) + key + data + struct.pack(">I",zlib.crc32(key+data))
    stride = size * 3
    rgb = bytearray(len(bgr))
    rgb[::3], rgb[1::3], rgb[2::3] = bgr[2::3], bgr[1::3], bgr[::3]
    rows = b"".join(b"\0"+rgb[i:i+stride] for i in range(0,len(rgb),stride))
    return (b"\x89PNG\r\n\x1a\n" + chunk(b"IHDR",struct.pack(">IIBBBBB",size,size,8,2,0,0,0))
            + chunk(b"IDAT",zlib.compress(rows,0)) + chunk(b"IEND",b""))

def bundle(k, model_dir, arches, wheels, bgr_dir, out):
    size, model_sha, pos, neg, origin, spdx, score = MODELS[k]
    detector = "virtual-" + k
    files = {"models/detector.onnx": checked(model_dir / "models" / (k+".onnx"), model_sha),
             "app/detector.py": (ROOT/"detector.py").read_bytes(),
             "app/kind.py": f"KIND = {k!r}\n".encode()}
    if k == "person":
        files["app/mp_persondet.py"] = checked(model_dir/"mp_persondet.py",
            "e530a8ebc3c218376d5dd1c13aa8ed39a850fac4dbcd6928144746b33477b9c7")
    files["assets/model-notice.json"] = js(dict(
        repository="https://github.com/opencv/opencv_zoo", commit=ZOO, directory="models/"+origin,
        modelSha256=model_sha, license=spdx, licenseText=json.loads((ROOT/"licenses.json").read_bytes())[k],
        notice=("MediaPipe Pose detector converted from TFLite to FP32 ONNX by OpenCV Zoo; wrapper unchanged."
                if k == "person" else "YuNet OpenCV Zoo ONNX model unchanged; category box only.")))
    with (bgr_dir/(k+".bgr")).open("rb") as clip:
        for role, frame, digest in [("positive",6,pos),("negative",19,neg)]:
            clip.seek(frame*size*size*3)
            data = clip.read(size*size*3)
            if sha(data) != digest:
                raise ValueError(f"{k}:{role} sample differs from #165")
            files[f"samples/{role}.png"] = sample_png(data,size)
    files["samples/expected.json"] = js({"positive":[{"detectionType":detector}],"negative":[]})
    files["schemas/params.json"] = js({"type":"object","additionalProperties":False,
        "properties":{"scoreThreshold":{"type":"number","minimum":score,"maximum":1,"default":score}}})
    cp, wp, pip = [], [], []
    for i in json.loads((ROOT/"conda-arm64.json").read_bytes()):
        p = R+"conda-pkgs/"+i["fn"]
        files[p] = checked(arches/i["fn"],i["sha256"])
        cp.append(dict(path=p,sha256=i["sha256"]))
    for name,ver,fname,pin in json.loads((ROOT/"aarch64-wheel-lock.json").read_bytes()):
        p = R+"wheels/"+fname
        files[p] = checked(wheels/fname,pin)
        wp.append(dict(path=p,sha256=pin))
        pip.append(f"{'opencv-python-headless' if name == 'opencv' else name}=={ver} --hash=sha256:{pin}\n")
    profile = dict(id="cpu-linux-arm64-fixture",platform="linux/arm64",condaSubdir="linux-aarch64",
        accelerator="cpu",baseProfile="py311-cpu",environment=R+"environment.yml",condaLock=R+"conda-lock.yml",
        pipLock=R+"pip.lock",artifactIndex=R+"artifacts.json",explicitLocal=R+"explicit-local.txt",
        condaPackages=R+"conda-pkgs",wheelhouse=R+"wheels")
    files[profile["environment"]] = js(dict(name="vog-synthetic-"+k,channels=["nodefaults"],
                                             dependencies=["python=3.12.11","pip=25.1.1"]))
    files[profile["condaLock"]] = js(dict(version=1,packages=cp))
    files[profile["artifactIndex"]] = js(cp+wp)
    files[profile["explicitLocal"]] = ("@EXPLICIT\n"+"".join(i["path"]+"\n" for i in cp)).encode()
    files[profile["pipLock"]] = "".join(pip).encode()
    plugin = "voglander.synthetic-"+k
    files["plugin.yaml"] = js(dict(apiVersion="vision.v1",id=plugin,version="0.1.0",entrypoint="app.detector",
        detectors=[dict(id=detector,label="Synthetic fixture / "+k,paramsSchema="schemas/params.json")],runtimes=[profile],
        assets=[dict(path=n,sha256=sha(files[n])) for n in ("models/detector.onnx","assets/model-notice.json")],
        selfTest=dict(entrypoint="app.detector",positive="samples/positive.png",negative="samples/negative.png",
                      expected="samples/expected.json")))
    files["checksums.sha256"] = "".join(f"{sha(v)}  {n}\n" for n,v in sorted(files.items())).encode()
    path = out/(plugin+"-0.1.0-arm64-fixture.zip")
    with zipfile.ZipFile(path,"x",allowZip64=False) as archive:
        for name, data in sorted(files.items()):
            meta = zipfile.ZipInfo(name,(1980,1,1,0,0,0))
            meta.create_system,meta.external_attr = 3,0o100444<<16
            archive.writestr(meta,data,compress_type=zipfile.ZIP_STORED)
    return dict(id=plugin,version="0.1.0",detector=detector,artifact=path.name,
        sha256=sha(path.read_bytes()),manifestSha256=sha(files["plugin.yaml"]),bytes=path.stat().st_size,
        profile=profile["id"],productionRuntimeVerified=False,intake64MiB=path.stat().st_size<=64*1024**2,published=False)

def main():
    ap = argparse.ArgumentParser(description=__doc__)
    for field in ("model-dir","archives","wheel-dir","bgr-dir","out"):
        ap.add_argument("--"+field,type=Path,required=True)
    a = ap.parse_args()
    a.out.mkdir(mode=0o700)
    print(js([bundle(k,a.model_dir,a.archives,a.wheel_dir,a.bgr_dir,a.out) for k in MODELS]).decode(),end="")

if __name__ == "__main__":
    main()
