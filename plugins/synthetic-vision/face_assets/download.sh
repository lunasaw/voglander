#!/bin/sh
set -eu
dir="$(CDPATH= cd -- "$(dirname -- "$0")" && pwd)"
base=https://media.githubusercontent.com/media/opencv/opencv_zoo/48b10fa505aeb51fbd127fc60a5c660040e823b7/models
curl -fsSL --retry 2 "$base/face_detection_yunet/face_detection_yunet_2023mar.onnx" -o "$dir/yunet.onnx"
curl -fsSL --retry 2 "$base/face_recognition_sface/face_recognition_sface_2021dec.onnx" -o "$dir/sface.onnx"
cd "$dir"
sha256sum -c <<'CHECKSUM'
0ba9fbfa01b5270c96627c4ef784da859931e02f04419c829e83484087c34e79  sface.onnx
8f2383e4dd3cfbb4553ea8718107fc0423210dc964f9f4280604804ed2552fa4  yunet.onnx
CHECKSUM
licenses=https://raw.githubusercontent.com/opencv/opencv_zoo/48b10fa505aeb51fbd127fc60a5c660040e823b7/models
curl -fsSL --retry 2 "$licenses/face_detection_yunet/LICENSE" -o LICENSE-yunet
curl -fsSL --retry 2 "$licenses/face_recognition_sface/LICENSE" -o LICENSE-sface
