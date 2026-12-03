"""Rebuild the bundled detector from a deterministic synthetic dataset."""
import os
import tempfile
from pathlib import Path
from random import Random
from shutil import copyfile
from unittest.mock import patch

os.environ.setdefault("OMP_NUM_THREADS", "2")
os.environ.setdefault("MKL_NUM_THREADS", "2")

from fixtures import CHARACTERS, draw_scene, scene
import numpy as np
from ultralytics import YOLO

ROOT = Path(__file__).resolve().parent


def dataset(root):
    for split, count, seed in (("train", 256, 714), ("val", 64, 388)):
        images, labels = (root / folder / split for folder in ("images", "labels"))
        images.mkdir(parents=True)
        labels.mkdir(parents=True)
        rng = Random(seed)
        for i in range(count):
            names = rng.sample(list(CHARACTERS), i % 3)
            robots = [(name, rng.randrange(37+82*j, 68+82*j), rng.randrange(38, 155), rng.randrange(15, 30))
                      for j, name in enumerate(names)]
            img, targets = draw_scene(rng.randrange(100000), robots)
            img.save(images / f"{i:04d}.png")
            (labels / f"{i:04d}.txt").write_text("".join(
                " ".join(str(v) for v in target)+"\n" for target in targets))
    config = root / "fixtures.yaml"
    config.write_text(f"path: {root}\ntrain: images/train\nval: images/val\nnames: {list(CHARACTERS)}\n")
    return config


def check(detector):
    # Held-out time series: two classes in the room and a negative blank frame.
    for source, a, b in (("north", 0, 1), ("studio", 2, 0), ("south", 1, 2)):
        frames = [np.asarray(scene(source, i))[:, :, ::-1].copy() for i in (0, 23)]
        empty, present = detector.predict(frames, imgsz=192, conf=.50, device="cpu", verbose=False)
        assert not len(empty.boxes), f"{source}: false positive on empty scene"
        assert set(map(int, present.boxes.cls.tolist())) == {a, b}, f"{source}: wrong classes"


if __name__ == "__main__":
    target = ROOT / "weights.pt"
    with tempfile.TemporaryDirectory() as tmp:
        folder = Path(tmp)
        detector = YOLO(str(ROOT / "model.yaml"), task="detect")
        # No font download, no network, no pretrained weights or external assets.
        with patch("ultralytics.data.utils.check_font"):
            detector.train(data=str(dataset(folder)), epochs=22, imgsz=192, batch=16,
                           pretrained=False, device="cpu", workers=0, plots=False,
                           hsv_h=0.0, hsv_s=0.10, hsv_v=0.15, mosaic=0, mixup=0,
                           degrees=0, translate=0.1, scale=0.16, fliplr=0.5,
                           project=str(folder), name="fit", seed=51)
        best = folder / "fit" / "weights" / "best.pt"
        check(YOLO(str(best)))
        copyfile(best, target)
