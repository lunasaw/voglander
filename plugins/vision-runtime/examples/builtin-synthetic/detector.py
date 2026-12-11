"""Synthetic fixture-only category adapter, emitting no landmarks or identity."""
import argparse
import json
from pathlib import Path
import cv2 as cv
from .kind import KIND

DETECTOR = "virtual-person" if KIND == "person" else "virtual-face"
SCORE = .5 if KIND == "person" else .6

def detect_categories(frame, score_threshold=SCORE):
    if not SCORE <= score_threshold <= 1:
        raise ValueError("scoreThreshold out of range")
    cv.setNumThreads(1)
    cv.ocl.setUseOpenCL(False)
    model = str(Path(__file__).resolve().parent.parent / "models" / "detector.onnx")
    if KIND == "person":
        from .mp_persondet import MPPersonDet
        hits = MPPersonDet(model, scoreThreshold=score_threshold, nmsThreshold=.30,
                          backendId=cv.dnn.DNN_BACKEND_OPENCV,
                          targetId=cv.dnn.DNN_TARGET_CPU).infer(frame)
    else:
        h, w = frame.shape[:2]
        _, hits = cv.FaceDetectorYN.create(model, "", (w,h), score_threshold=score_threshold,
            nms_threshold=.30, backend_id=cv.dnn.DNN_BACKEND_OPENCV, target_id=cv.dnn.DNN_TARGET_CPU).detect(frame)
    return [{"detectionType": DETECTOR} for _ in (() if hits is None else hits)]

def main():
    ap = argparse.ArgumentParser(description=__doc__)
    ap.add_argument("--positive", required=True)
    ap.add_argument("--negative", required=True)
    args = ap.parse_args()
    def read(path):
        image = cv.imread(path, cv.IMREAD_COLOR)
        if image is None:
            raise ValueError("invalid reviewed synthetic PNG")
        return detect_categories(image)
    print(json.dumps({"positive": read(args.positive), "negative": read(args.negative)}, separators=(",", ":")))

if __name__ == "__main__":
    main()
