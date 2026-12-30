"""Build on a macOS arm64 staging host from the selected P0 build outputs."""
import argparse
import hashlib
import json
from pathlib import Path
import shutil
import subprocess
import xml.etree.ElementTree as ET
import zipfile

import gallery
import native

HERE = Path(__file__).resolve().parent
ROOT = HERE.parents[2]
MODEL_SHA = "eb3bb8268828aeaf515cec23a4bfafd793944a86fe9af94ba7823609c14522a9"
WORKER_SHA = "c4b9ae5cc3df4c95570b3bf01468c1c07f91082a42681f434f2609acf673539b"


def sha(path):
    with path.open("rb") as f:
        return hashlib.file_digest(f, "sha256").hexdigest()


def revision(repo):
    return subprocess.check_output(["git", "-C", repo, "rev-parse", "HEAD"], text=True).strip()


def backend(out, build, jdk):
    # Reuse the ordered dependencies of the verified Maven run. Do not ship the
    # report, JVM properties, absolute paths or unrelated integration fixtures.
    report = next((build / "voglander-web/target/surefire-reports").glob("TEST-*.xml"))
    cp = ET.parse(report).find(".//property[@name='java.class.path']").get("value")
    entries = [Path(p) for p in cp.split(":") if p]
    engine = next(p for p in entries if p.name.startswith("junit-platform-engine-"))
    entries.append(Path(str(engine).replace("junit-platform-engine", "junit-platform-launcher")))
    classes = out / "demo"
    classes.mkdir(parents=True)
    paths = [classes]
    for src in entries:
        if src.name == "test-classes":
            for name in ("application.yml", "application-test.yml", "schema-sqlite.sql"):
                shutil.copyfile(src / name, classes / name)
            group = Path("io/github/lunasaw/voglander/service/task")
            (classes / group).mkdir(parents=True)
            for item in (src / group).glob("Vision*Mps*.class"):
                shutil.copyfile(item, classes / group / item.name)
        elif src.name == "classes":
            dst = out / src.parents[1].name
            shutil.copytree(src, dst, ignore=shutil.ignore_patterns("*.db", "*.log", ".DS_Store"))
            paths.append(dst)
        elif src.suffix == ".jar":
            dst = out / "lib" / src.name
            if dst.exists():
                raise ValueError(src.name)
            dst.parent.mkdir(exist_ok=True)
            shutil.copyfile(src, dst)
            paths.append(dst)
        else:
            raise ValueError(src)
    (out / "classpath.txt").write_text("\n".join(str(p.relative_to(out)) for p in paths) + "\n")
    subprocess.run([jdk / "bin/javac", "-proc:none", "-encoding", "UTF-8", "-cp",
                    ":".join(map(str, paths)), "-d", classes, *HERE.glob("*.java")], check=True)


def python_runtime(out):
    exe = subprocess.check_output(["uv", "python", "find", "--managed-python", "--offline",
                                   "3.11.16"], text=True).strip()
    shutil.copytree(Path(exe).resolve().parents[1], out, symlinks=True,
                    ignore=shutil.ignore_patterns("__pycache__", "*.pyc"))
    # uv embeds its install prefix in sysconfig. Resolve it relative to this
    # interpreter even if the kit is launched through the private worker venv.
    config = out / "lib/python3.11/_sysconfigdata__darwin_darwin.py"
    prefix = str(Path(exe).resolve().parents[1])
    text = config.read_text().replace(prefix, "@KIT_PYTHON@")
    config.write_text(text + """
import sys
build_time_vars = {k: v.replace("@KIT_PYTHON@", sys.base_prefix) if isinstance(v, str) else v
                   for k, v in build_time_vars.items()}
""")
    subprocess.run(["uv", "pip", "install", "--offline", "--no-config", "--no-progress",
                    "--python", out / "bin/python3.11",
                    "--target", out / "lib/python3.11/site-packages", "-r", HERE / "requirements.txt"], check=True)
    # Console entry points have host shebangs. All bundled tools use python -m or absolute argv.
    scripts = out / "lib/python3.11/site-packages/bin"
    if scripts.is_dir():
        shutil.rmtree(scripts)


def simulator(out, src):
    target = out / "target"
    target.mkdir(parents=True)
    jar = Path("target/device-simulator-0.1.0-SNAPSHOT.jar")
    shutil.copyfile(src / jar, out / jar)
    shutil.copytree(src / "target/lib", target / "lib")
    (out / "scripts").mkdir()
    for name in ("VisionZlmSmoke.java", "vision-zlm-smoke.sh"):
        shutil.copy(src / "scripts" / name, out / "scripts")
    shutil.copy(src / "docs/media/person-assets.md", out)
    # Also expose the exact jar contents for local playback without an archive utility.
    media = out / "materials"
    media.mkdir()
    with zipfile.ZipFile(out / jar) as z:
        for name in z.namelist():
            path = Path(name)
            if path.parent == Path("media/vision") and path.suffix in (".tsv", ".jpg", ".mp4"):
                (media / path.name).write_bytes(z.read(name))
    if len((media / "index.tsv").read_text().splitlines()) != 27:
        raise ValueError("rebuild the simulator with bundled assets")


def seal(out):
    for path in out.rglob("*"):
        if path.is_symlink() and (path.readlink().is_absolute() or not path.resolve(strict=True).is_relative_to(out)):
            raise ValueError(f"non-portable link {path}")
    with (out / "SHA256SUMS").open("w") as manifest:
        for path in sorted(out.rglob("*")):
            if path.is_file() and path != out / "SHA256SUMS":
                print(sha(path), path.relative_to(out), sep="  ", file=manifest)


def package(args):
    out = args.dest.resolve()
    out.mkdir(mode=0o700, parents=True)
    worker = ROOT / "plugins/vision-runtime/realtime_worker.py"
    if sha(args.model) != MODEL_SHA or sha(worker) != WORKER_SHA:
        raise ValueError("P0 worker or model digest mismatch")
    jdk = Path(subprocess.check_output(["/usr/libexec/java_home", "-v", "17"], text=True).strip())
    shutil.copytree(jdk, out / "jdk", symlinks=True)
    native.stage(out / "bin")
    python_runtime(out / "python")
    backend(out / "backend", args.backend, jdk)
    simulator(out / "device", args.simulator)
    gallery.render(out)
    web = args.frontend / "apps/web-antd/dist"
    if '"/api"' not in next(web.glob("_app-config-*.js")).read_text():
        raise ValueError("build web-antd with /api")
    shutil.copytree(web, out / "web")
    for source in (args.model, worker, ROOT / "scripts/vision-mps-chain/run.py",
                   ROOT / "scripts/vision-mps-chain/observe.py", HERE / "kit.py",
                   HERE / "README.md", HERE / "requirements.txt", *HERE.glob("*.command")):
        shutil.copy(source, out)
    for folder, name in ((ROOT, "backend"), (args.frontend, "frontend"), (args.simulator, "simulator"),
                         (ROOT / "plugins/synthetic-vision", "plugin")):
        for license_file in folder.glob("LICENSE*"):
            if license_file.is_file():
                shutil.copyfile(license_file, out / "notices" / (name + "-" + license_file.name))
    (out / "versions.json").write_text(json.dumps({
        "backend": revision(args.backend), "frontend": revision(args.frontend),
        "device": revision(args.simulator), "modelSha256": MODEL_SHA, "workerSha256": WORKER_SHA,
        "platform": "macOS arm64 MPS", "profile": "isolated P0 acceptance",
    }, indent=2) + "\n")
    for src in (ROOT / "plugins/synthetic-vision/face_assets/README.md",
                args.simulator / "src/main/resources/media/README.md"):
        shutil.copyfile(src, out / "notices" / (src.parent.name + ".md"))
    seal(out)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    for arg in ("backend", "frontend", "simulator", "model", "dest"):
        parser.add_argument("--" + arg, type=Path, required=True)
    package(parser.parse_args())
