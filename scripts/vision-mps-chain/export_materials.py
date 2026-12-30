"""Export the existing plugin fixtures into device-simulator's built-in catalog."""
import argparse
import hashlib
import shutil
import subprocess
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
PLUGIN = ROOT / "plugins/synthetic-vision"
sys.path[:0] = [str(PLUGIN), str(ROOT / "plugins/vision-runtime/synthetic-media")]
import face_route
import fixture
import fixtures

PHOTOS = {
    "person-present": ("人员检测 · 有人", "c02019c4979c191eb739ddd944445ef408dad5679acab6fd520ef9d434bfbc63"),
    "person-absent": ("人员检测 · 无人", "f81cc44945b6cd0edadd97be6fb3fa8535a2a6cb5b6b04be42494d117b436257"),
}


def digest(path):
    return hashlib.sha256(path.read_bytes()).hexdigest()


def export(out, photos):
    out.mkdir(parents=True, exist_ok=False)
    index = []
    for name, path in zip(PHOTOS, photos, strict=True):
        title, expected = PHOTOS[name]
        if digest(path) != expected:
            raise ValueError(f"unexpected photo for {name}")
        shutil.copyfile(path, out / f"{name}.jpg")
        index.append((name, title, expected, "-"))

    def clip(name, title, width, height, rate, frames, second):
        movie = out / f"{name}.mp4"
        still = out / f"{name}.jpg"
        ffmpeg = ["ffmpeg", "-nostdin", "-loglevel", "error"]
        with subprocess.Popen([*ffmpeg, "-f", "rawvideo", "-pix_fmt", "rgb24", "-video_size",
                               f"{width}x{height}", "-framerate", str(rate), "-i", "pipe:0",
                               "-c:v", "libx264", "-threads", "1", "-preset", "ultrafast",
                               "-g", str(rate), "-pix_fmt", "yuv420p", "-movflags", "+faststart",
                               movie], stdin=subprocess.PIPE) as process:
            with process.stdin:
                for frame in frames:
                    process.stdin.write(frame)
            if process.wait():
                raise RuntimeError(name)
        subprocess.run([*ffmpeg, "-ss", str(second), "-i", movie, "-frames:v", "1",
                        "-q:v", "2", still], check=True)
        index.append((name, title, digest(still), digest(movie)))

    for camera, (title, *_) in fixtures.SOURCES.items():
        clip(f"robot-{camera}", f"机器人 · {title}", fixtures.SIZE, fixtures.SIZE, fixtures.FPS,
             (fixtures.scene(camera, n).tobytes() for n in range(fixtures.FRAMES)), 5)
    actors = face_route.prepare_assets(PLUGIN / "face_assets/actors.jpg")
    for actor, role in face_route.ACTORS.items():
        for camera, title in zip(face_route.CAMERAS, ["北门", "实验室", "西廊", "广场", "东门"], strict=True):
            clip(f"route-{actor}-{camera}", f"{role} · {title}", face_route.WIDTH, face_route.HEIGHT,
                 6, face_route.frame_series(actors, camera, actor), face_route.SCENES[camera][1] + 5)
    for row, title in zip(fixture.ROWS, ["几何人形", "几何头像"], strict=True):
        clip(row.removeprefix("fixture."), title, fixture.WIDTH, fixture.HEIGHT, fixture.FPS,
             (fixture.render(row, n) for n in range(fixture.FRAMES)), 2.3)
    for original in sorted((ROOT / "voglander-web/src/main/resources/tianyan-demo").glob("*.png")):
        name = "tianyan-" + original.stem.lower()
        still = out / f"{name}.jpg"
        subprocess.run(["ffmpeg", "-nostdin", "-loglevel", "error", "-i", original,
                        "-frames:v", "1", "-q:v", "2", still], check=True)
        movie = original.with_suffix(".mp4")
        if movie.exists():
            shutil.copyfile(movie, out / f"{name}.mp4")
        index.append((name, "天眼 · " + original.stem, digest(still), digest(movie) if movie.exists() else "-"))
    (out / "index.tsv").write_text("".join("\t".join(row) + "\n" for row in index), encoding="utf-8")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("output", type=Path)
    parser.add_argument("photos", type=Path, nargs=2, metavar="JPEG")
    args = parser.parse_args()
    export(args.output, args.photos)
