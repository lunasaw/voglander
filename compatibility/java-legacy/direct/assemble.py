"""Produce an ordinary two-module replacement and a self-contained Boot distribution for pre-DTO clients."""
import argparse
from copy import copy
from hashlib import sha256
from pathlib import Path
from tempfile import TemporaryDirectory
from zipfile import ZipFile, ZipInfo, ZIP_DEFLATED, ZIP_STORED
import json
import os
import subprocess

HERE = Path(__file__).resolve().parent
ROOT = HERE.parents[2]
CLASSES = "BOOT-INF/classes/"
LIB = "BOOT-INF/lib/"


def require(condition, message):
    if not condition:
        raise ValueError(message)


def digest(path):
    with path.open("rb") as stream:
        h = sha256()
        for block in iter(lambda: stream.read(1024 * 1024), b""):
            h.update(block)
    return h.hexdigest()


def check_archive(archive):
    names = archive.namelist()
    require(len(names) == len(set(names)), "duplicate entries")
    for name in names:
        require(not Path(name).is_absolute() and ".." not in Path(name).parts, name)
        # Spring Boot creates an empty marker even for an unsigned executable JAR.
        if name == "META-INF/BOOT.SF" and archive.getinfo(name).file_size == 0 and any(
                n.startswith(CLASSES) for n in names):
            continue
        if name.upper().startswith("META-INF/") and name.upper().endswith((".RSA", ".DSA", ".EC", ".SF")):
            raise ValueError("build the distribution before signing")


def emit(source, target, changes, stored=()):
    with ZipFile(source) as old, ZipFile(target, "x") as new:
        check_archive(old)
        new.comment = old.comment
        for info in old.infolist():
            path = changes.get(info.filename)
            if info.filename in stored:
                require(info.compress_type == ZIP_STORED, "Boot requires stored libraries")
            new.writestr(copy(info), path.read_bytes() if path else old.read(info))
        for name in sorted(set(changes) - set(old.namelist())):
            require(name.endswith("/ControllerCalls.class") or name.endswith("/ManagerCalls.class"), name)
            new.writestr(ZipInfo(name), changes[name].read_bytes(), compress_type=ZIP_DEFLATED)
    with ZipFile(target) as result:
        require(result.testzip() is None, "corrupt output")
        for key, file in changes.items():
            require(result.read(key) == file.read_bytes(), key)


def compile_adapters(work, asm, libraries, base, added):
    tool = work / "tool"
    tool.mkdir()
    compiler = ["javac", "--release", "17", "-proc:none", "-g:source,lines"]
    subprocess.run([*compiler, "-cp", asm, "-d", tool, HERE / "DirectBridges.java"], check=True)
    for module, file in [("manager", "ManagerCalls.java"), ("web", "ControllerCalls.java")]:
        target = added / module
        target.mkdir(parents=True)
        subprocess.run([*compiler, "-cp", os.pathsep.join(map(str, libraries)), "-d", target, HERE / file],
                       check=True)
    subprocess.run(["java", "-cp", str(tool) + os.pathsep + asm, "DirectBridges", base, added], check=True)


def assemble(boot, plain, manager, asm, out, work):
    base, added = work / "input", work / "added"
    libraries = [plain]
    with ZipFile(boot) as app, ZipFile(plain) as web, ZipFile(manager) as data:
        for archive in (app, web, data):
            check_archive(archive)
        manager_name = LIB + manager.name
        require(app.read(manager_name) == manager.read_bytes(), "different manager builds")
        app_classes = {n[len(CLASSES):] for n in app.namelist() if n.startswith(CLASSES) and n.endswith(".class")}
        require(app_classes == {n for n in web.namelist() if n.endswith(".class")}, "different web inputs")
        for name in app_classes:
            require(app.read(CLASSES + name) == web.read(name), name)
        for module, archive in [("manager", data), ("web", web)]:
            for name in archive.namelist():
                if name.endswith(".class"):
                    archive.extract(name, base / module)
        for name in app.namelist():
            if name.startswith(LIB) and name.endswith(".jar"):
                libraries.append(Path(app.extract(name, work)))
    compile_adapters(work, asm, libraries, base, added)
    delta = {}
    for module in ("manager", "web"):
        directory = added / module
        delta[module] = {f.relative_to(directory).as_posix(): f for f in directory.rglob("*.class")}
    require(len(delta["manager"]) == 6 and len(delta["web"]) == 4, "unexpected adapter outputs")
    result = work / "dist"
    (result / "modules").mkdir(parents=True)
    (result / "boot").mkdir()
    api = result / "modules" / manager.name
    emit(manager, api, delta["manager"])
    emit(plain, result / "modules" / "voglander-web.jar", delta["web"])
    changes = {CLASSES + name: file for name, file in delta["web"].items()}
    changes[manager_name] = api
    emit(boot, result / "boot" / boot.name, changes, [manager_name])
    manifest = {
        "target": "pre-DTO Java clients (90ab8c36)",
        "standard": {v.name: digest(v) for v in [boot, plain, manager]},
        "distribution": {v.relative_to(result).as_posix(): digest(v) for v in sorted(result.rglob("*.jar"))},
        "classes": {n: digest(v) for module in delta.values() for n, v in sorted(module.items())},
    }
    (result / "manifest.json").write_text(json.dumps(manifest, indent=2) + "\n")
    require(not out.exists(), "destination already exists")
    result.rename(out)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--asm-classpath", required=True, help="ASM and ASM tree from the web test classpath")
    parser.add_argument("output", type=Path, help="new directory on the destination filesystem")
    args = parser.parse_args()
    target = args.output.absolute()
    require(not target.exists(), "refusing to replace existing artifacts")
    web_dir = ROOT / "voglander-web/target"
    jars = [p for p in (ROOT / "voglander-manager/target").glob("voglander-manager-*.jar")
            if not p.name.endswith(("-sources.jar", "-javadoc.jar", "-tests.jar"))]
    require(len(jars) == 1, "expected one manager JAR from the same reactor")
    with TemporaryDirectory(dir=target.parent) as scratch:
        assemble(web_dir / "voglander.jar", web_dir / "voglander.jar.original", jars[0],
                 args.asm_classpath, target, Path(scratch))
