"""Public dependency preparation only. The offline fixture never calls this module."""
import hashlib, json, pathlib, sys, urllib.request

PIN="48b10fa505aeb51fbd127fc60a5c660040e823b7"
ROOT="https://media.githubusercontent.com/media/opencv/opencv_zoo/"+PIN+"/models/"
weights={
    "models/person.onnx":("person_detection_mediapipe/person_detection_mediapipe_2023mar.onnx","47fd5599d6fa17608f03e0eb0ae230baa6e597d7e8a2c8199fe00abea55a701f"),
    "models/face.onnx":("face_detection_yunet/face_detection_yunet_2023mar.onnx","8f2383e4dd3cfbb4553ea8718107fc0423210dc964f9f4280604804ed2552fa4"),
}
home=pathlib.Path(sys.argv[1]).resolve()
def download(absolute,target,digest):
    target.parent.mkdir(parents=True,exist_ok=True)
    data=urllib.request.urlopen(absolute,timeout=60).read(70*1024*1024+1)
    assert len(data)<70*1024*1024 and hashlib.sha256(data).hexdigest()==digest,(absolute,digest)
    target.write_bytes(data)
for target,(path,digest) in weights.items():download(ROOT+path,home/target,digest)
download(f"https://raw.githubusercontent.com/opencv/opencv_zoo/{PIN}/models/person_detection_mediapipe/mp_persondet.py",
         home/"mp_persondet.py","e530a8ebc3c218376d5dd1c13aa8ed39a850fac4dbcd6928144746b33477b9c7")
locks=json.loads(pathlib.Path(__file__).with_name("aarch64-wheel-lock.json").read_text())
for label,version,name,digest in locks:
    project={"opencv":"opencv-python-headless","numpy":"numpy"}[label]
    metadata=json.load(urllib.request.urlopen(f"https://pypi.org/pypi/{project}/{version}/json",timeout=20))
    row,=[rec for rec in metadata["urls"] if rec["filename"]==name and rec["digests"]["sha256"]==digest]
    assert row["url"].startswith("https://files.pythonhosted.org/")
    download(row["url"],home/"wheelhouse"/name,digest)
