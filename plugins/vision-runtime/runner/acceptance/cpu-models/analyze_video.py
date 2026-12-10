"""Bounded synthetic CPU inference: true local FIFO MPEG-TS + independent MP4 seek."""
import os, hashlib, pathlib, threading, time, sys, json, tempfile
os.environ["OPENCV_FFMPEG_CAPTURE_OPTIONS"]="probesize;32768|analyzeduration;100000|threads;1"
import cv2 as cv, numpy as np
sys.path.insert(0,"/fixture")
from mp_persondet import MPPersonDet
P=pathlib.Path("/fixture")
cv.setNumThreads(1)
cv.ocl.setUseOpenCL(False)
FRAMES=44
FPS=10
POS=[i for i in range(FRAMES) if 6<=i<=16 or 25<=i<=36]
NEG=[i for i in range(FRAMES) if i not in POS]
def sha(frame): return hashlib.sha256(frame.tobytes()).hexdigest()
def model_for(kind):
    if kind=="person":
        model=MPPersonDet(str(P/"models/person.onnx"),scoreThreshold=.5,nmsThreshold=.3,
            backendId=cv.dnn.DNN_BACKEND_OPENCV,targetId=cv.dnn.DNN_TARGET_CPU)
        def detect(frame):
            vals=model.infer(frame)
            return [(float(row[-1]),[float(v) for v in row[8:10]]) for row in vals]
        return detect
    model=cv.FaceDetectorYN.create(str(P/"models/face.onnx"),"",(320,320),score_threshold=.60,nms_threshold=.30,
            backend_id=cv.dnn.DNN_BACKEND_OPENCV,target_id=cv.dnn.DNN_TARGET_CPU)
    def detect(frame):
        _,vals=model.detect(frame)
        return [] if vals is None else [(float(row[-1]),[float(row[0]+row[2]/2),float(row[1]+row[3]/2)]) for row in vals]
    return detect

def observe(capture,detect):
    i,events,shas=0,[],{}
    active=None
    counter=0
    over=0
    first=None
    while i<=FRAMES:
        ok,frame=capture.read()
        if not ok: break
        shas[i]=sha(frame)
        rows=detect(frame)
        if len(rows)>1: over+=1
        if rows:
            confidence,center=max(rows,key=lambda v:v[0])
            if active is None or np.linalg.norm(np.array(center)-np.array(active))>frame.shape[1]*.15:
                counter+=1
            active=center
            if first is None: first=time.monotonic()
            events.append({"frame":i,"seconds":i/FPS,"track":str(counter),"confidence":round(confidence,6),
                           "center":[round(x,3) for x in center],"frameSha256":shas[i]})
        else:
            active=None
        i+=1
    capture.release()
    return {"decoded":i,"events":events,"multipleDetections":over},shas,first

def decode_file(path,detect):
    return observe(cv.VideoCapture(str(path),cv.CAP_FFMPEG),detect)

def decode_live(path,detect):
    ts=path.read_bytes()
    assert len(ts)%188==0
    status={}
    writer_errors=[]
    with tempfile.TemporaryDirectory() as state:
        fifo=pathlib.Path(state,"simulated.ts")
        os.mkfifo(fifo,0o600)
        def write():
            try:
                with fifo.open("wb",buffering=0) as target:
                    status["start"]=time.monotonic()
                    # Approximate 4.4 seconds live pacing, preserving MPEG-TS packet boundaries.
                    chunk=188*7
                    chunks=(len(ts)+chunk-1)//chunk
                    for n in range(chunks):
                        planned=status["start"]+4.4*n/chunks
                        time.sleep(max(0,planned-time.monotonic()))
                        start=n*chunk
                        target.write(ts[start:start+chunk])
                status["sent"]=time.monotonic()
            except (OSError,ValueError) as exc:writer_errors.append(type(exc).__name__)
        sender=threading.Thread(target=write,daemon=True)
        sender.start()
        result,shas,first=decode_file(fifo,detect)
        sender.join(timeout=6)
        result["packets"]=len(ts)//188
        result["firstBeforeProducerEnd"]=bool(first and status.get("sent") and first<status["sent"])
        result["elapsedMsToFirstDetection"]=None if first is None or "start" not in status else round((first-status["start"])*1000)
        result["producerErrors"]=writer_errors
        return result,shas

def independent_seek(mp4,frame,detect):
    c=cv.VideoCapture(str(mp4),cv.CAP_FFMPEG)
    try:
        assert c.isOpened()
        assert abs(c.get(cv.CAP_PROP_FPS)-FPS)<.01
        assert c.set(cv.CAP_PROP_POS_FRAMES,frame)
        ok,im=c.read()
        assert ok
        return sha(im),len(detect(im))
    finally:c.release()

final={}
failures=[]
for kind in ("person","face"):
    detect=model_for(kind)
    video=P/(kind+".mp4")
    offline,offline_sha,_=decode_file(video,detect)
    online,online_sha=decode_live(P/(kind+".ts"),detect)
    tracking={}
    for label,item,shas in (("offline",offline,offline_sha),("online",online,online_sha)):
        route=[e["frame"] for e in item["events"]]
        numbers=[e["track"] for e in item["events"]]
        if item["decoded"]!=FRAMES or route!=POS or item["multipleDetections"]!=0:
            failures.append(f"{kind}/{label}: frames/counts or positives differ")
        if numbers!=["1"]*11+["2"]*12:
            failures.append(f"{kind}/{label}: anonymous runs/gap differ")
        if label=="online" and (not item["firstBeforeProducerEnd"] or item["producerErrors"]):
            failures.append(f"{kind}: paced FIFO was not observed live")
        if len(item["events"])>1:
            a=item["events"][0]["center"][0]; b=item["events"][min(10,len(item["events"])-1)]["center"][0]
            if abs(b-a)<12: failures.append(f"{kind}/{label}: no meaningful horizontal movement")
        checks=[]
        for ix in (6,19,25):
            match,count=independent_seek(video,ix,detect)
            equal=match==shas.get(ix)
            checks.append({"frame":ix,"seconds":ix/FPS,"seekSha256":match,"matchesDetectionInput":equal,"detections":count})
            if not equal or count!=int(ix in POS):failures.append(f"{kind}/{label}: independently replayed frame {ix} differed")
        item["seekChecks"]=checks
        item["negativeCount"]=item["decoded"]-len(item["events"])
        tracking[label]=item
    if online_sha!=offline_sha:failures.append(f"{kind}: decoded online/offline frame bytes differ")
    final[kind]=tracking
report={"target":"DNN_TARGET_CPU","expectedFrames":FRAMES,"expectedPositive":len(POS),"expectedNegative":len(NEG),
        "channels":final,"failures":failures}
print(json.dumps(report,indent=2))
raise SystemExit(bool(failures))
