"""Encode-ready raw frames synthesized with no photographs or reference media."""
from pathlib import Path
import cv2 as cv, numpy as np
from synthetic_renders import background, torso_scene, portrait
cv.setNumThreads(1)
cv.ocl.setUseOpenCL(False)

def expected(i):return 6<=i<=16 or 25<=i<=36
def shift(i):return (i-11)*3 if i<=16 else (31-i)*3
for kind,positive in (("person",torso_scene()),("face",portrait())):
    blank=background(positive.shape[0])
    if kind=="person":
        cv.rectangle(blank,(0,356),(479,479),(96,107,104),-1)
    with Path("/generated",kind+".bgr").open("wb") as sink:
        for i in range(44):
            if expected(i):
                m=np.float32([[1,0,shift(i)],[0,1,0]])
                frame=cv.warpAffine(positive,m,(positive.shape[1],positive.shape[0]),borderMode=cv.BORDER_REFLECT_101)
            else:
                frame=blank
            assert sink.write(frame.tobytes())==frame.nbytes
