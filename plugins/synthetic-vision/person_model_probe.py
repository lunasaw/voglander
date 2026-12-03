"""Offline, manual detector check on a locally supplied image. Does not identify people."""
from argparse import ArgumentParser
from pathlib import Path

if __name__ == '__main__':
    parser = ArgumentParser(description=__doc__)
    parser.add_argument('--weights', type=Path, required=True, help='Trusted official Ultralytics YOLO11n weights')
    parser.add_argument('--image', type=Path, required=True, help='An authorized local test image')
    parser.add_argument('--output', type=Path, required=True, help='Path for the rendered result')
    args = parser.parse_args()
    if not args.weights.is_file() or not args.image.is_file():
        parser.error('Weights and image must be existing local files')
    from ultralytics import YOLO
    result, = YOLO(str(args.weights.absolute())).predict(
        str(args.image.absolute()), classes=[0], conf=.40, device='cpu', verbose=False)
    print(f'person detections: {len(result.boxes)}; scores: {result.boxes.conf.tolist()}')
    result.save(filename=str(args.output))
