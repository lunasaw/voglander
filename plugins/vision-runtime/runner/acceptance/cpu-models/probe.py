"""Render invented figures procedurally; no input photos, video, assets or identities."""
import cv2 as cv
import numpy as np
import sys, pathlib, hashlib, json
root=pathlib.Path(__file__).resolve().parent
sys.path.insert(0,str(root))
from mp_persondet import MPPersonDet

def background(size):
    y,x=np.mgrid[:size,:size].astype(np.float32)
    u=(x-size*.42)**2+(y-size*.25)**2
    c=np.clip(1-u/(size*size),0,1)
    return (np.dstack([145+47*c,143+45*c,134+44*c])).astype(np.uint8)

def ellipse(canvas,cx,cy,rx,ry,color):
    h,w=canvas.shape[:2]
    x0,x1=max(0,int(cx-rx)),min(w,int(cx+rx+1))
    y0,y1=max(0,int(cy-ry)),min(h,int(cy+ry+1))
    y,x=np.mgrid[y0:y1,x0:x1].astype(np.float32)
    a=(x-cx)/rx;b=(y-cy)/ry
    z=np.sqrt(np.maximum(0,1-a*a-b*b))
    light=np.clip(.73+.30*z-.10*a-.13*b,.60,1.14)
    inside=a*a+b*b<=1
    region=canvas[y0:y1,x0:x1]
    rgb=(light[...,None]*np.asarray(color,dtype=np.float32)).clip(0,255).astype(np.uint8)
    region[inside]=rgb[inside]

def face(image,cx,cy,s,skin=(113,157,200),hair=(42,48,61)):
    def e(x,y,a,b,c):ellipse(image,cx+x*s,cy+y*s,max(1,a*s),max(1,b*s),c)
    def line(points,c,th):cv.polylines(image,[np.array([(int(cx+x*s),int(cy+y*s)) for x,y in points],np.int32)],False,c,max(1,round(th*s)),cv.LINE_AA)
    e(0,1,39,50,hair)
    e(-33,5,10,17,skin);e(33,5,10,17,skin)
    e(0,7,35,45,skin)
    e(0,-29,35,18,hair);e(-18,-33,20,11,hair)
    line([(-28,-10),(-18,-15),(-9,-11)],hair,2.5);line([(8,-11),(18,-15),(29,-10)],hair,2.5)
    for ex in (-16,16):
        e(ex,-4,10,6,(225,231,235));e(ex,-4,4,6,(76,93,106));e(ex,-4,2.8,4,(33,40,48));e(ex-1,-6,1.1,1.6,(241,244,246))
        line([(ex-10,-4),(ex,-9),(ex+10,-4)],(57,66,82),1.2)
    e(0,11,6.5,14,(104,145,185));e(0,19,9,5,(124,154,196))
    e(-3,21,2,1.4,(55,81,118));e(4,21,2,1.3,(55,81,118))
    e(0,31,12,4,(98,114,164));line([(-11,31),(0,33),(11,31)],(57,80,116),1.6)
    e(0,39,10,3,(111,151,190))

def poly(image,points,c):
    cv.fillConvexPoly(image,np.asarray(points,np.int32),c,lineType=cv.LINE_AA)

def torso_scene():
    im=background(480)
    cv.rectangle(im,(0,356),(479,479),(96,107,104),-1)
    ellipse(im,246,433,97,15,(65,78,75))
    for x,dx in [(201,3),(251,-9)]:
        poly(im,[(x,248),(x+46,248),(x+39+dx,416),(x+9+dx,422)],(62,83,116))
        ellipse(im,x+18+dx,426,30,12,(41,48,57))
        cv.line(im,(x+18,277),(x+16+dx,416),(80,108,142),3,cv.LINE_AA)
    cv.line(im,(175,155),(141,245),(101,133,167),35,cv.LINE_AA)
    cv.line(im,(303,156),(324,248),(101,133,167),34,cv.LINE_AA)
    ellipse(im,136,266,15,23,(113,157,200));ellipse(im,330,266,15,24,(113,157,200))
    poly(im,[(171,140),(222,119),(261,121),(311,145),(295,274),(189,274)],(105,151,195))
    poly(im,[(177,154),(210,134),(204,267),(188,271)],(80,113,153))
    ellipse(im,240,124,17,21,(102,137,172))
    face(im,240,83,.83)
    line_points=np.array([[217,132],[239,152],[261,132]],dtype=np.int32)
    cv.polylines(im,[line_points],False,(67,103,143),4,cv.LINE_AA)
    cv.line(im,(240,154),(237,265),(84,125,168),2,cv.LINE_AA)
    return im

def portrait():
    im=background(320)
    ellipse(im,160,320,130,63,(86,118,167))
    ellipse(im,160,252,37,54,(100,139,182))
    face(im,160,146,1.75)
    return im

cv.setNumThreads(1)
cv.ocl.setUseOpenCL(False)
person=MPPersonDet(str(root/"models/person.onnx"),scoreThreshold=.5,nmsThreshold=.3,backendId=cv.dnn.DNN_BACKEND_OPENCV,targetId=cv.dnn.DNN_TARGET_CPU)
yunet=cv.FaceDetectorYN.create(str(root/"models/face.onnx"),"", (320,320),score_threshold=.60,nms_threshold=.30,
                              backend_id=cv.dnn.DNN_BACKEND_OPENCV,target_id=cv.dnn.DNN_TARGET_CPU)
summary={}
for kind,im in [("person",torso_scene()),("face",portrait())]:
    blank=background(im.shape[0])
    if kind=="person":
        rows=person.infer(im);negative=person.infer(blank)
        scores=[float(row[-1]) for row in rows]
        landmarks=[{"hip":[float(t) for t in row[4:6]],"shoulders":[float(t) for t in row[8:10]]} for row in rows]
    else:
        _,rows=yunet.detect(im);_,negative=yunet.detect(blank)
        rows=[] if rows is None else rows
        negative=[] if negative is None else negative
        scores=[float(row[-1]) for row in rows]
        # Only a category bounding box; never export landmarks, embeddings, feature templates or identity.
        landmarks=[{"bbox":[float(t) for t in row[:4]]} for row in rows]
    summary[kind]={"positiveCount":len(rows),"negativeCount":len(negative),"scores":scores,"region":landmarks,
                   "fixtureRawBgrSha256":hashlib.sha256(im.tobytes()).hexdigest()}
print(json.dumps({"opencv":cv.__version__,"numpy":np.__version__,"backend":"DNN_BACKEND_OPENCV","target":"DNN_TARGET_CPU","observed":summary},indent=2))
