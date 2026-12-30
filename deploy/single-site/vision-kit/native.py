"""Collect macOS executables with their non-system libraries. Only edit staged copies."""
from pathlib import Path
import shutil
import subprocess
import sys


def output(*args):
    return subprocess.check_output(args, text=True)


def stage(dest):
    dest.mkdir()
    seen = {}
    pending = [Path(shutil.which(name)) for name in ("redis-server", "ffmpeg", "ffprobe")]
    while pending:
        source = pending.pop()
        if source.name in seen:
            if seen[source.name] != source.resolve():
                raise ValueError(f"different libraries named {source.name}")
            continue
        seen[source.name] = source.resolve()
        target = dest / source.name
        shutil.copyfile(source, target)
        target.chmod(0o755)
        changes = []
        for line in output("otool", "-L", source).splitlines()[1:]:
            dep = line.strip().split(" (compatibility")[0]
            if dep.startswith(("/System/", "/usr/lib/")):
                continue
            if dep.startswith(("@loader_path/", "@rpath/")):
                local = source.parent / dep.split("/", 1)[1]
            elif dep.startswith("/"):
                local = Path(dep)
            else:
                raise RuntimeError(dep)
            if local.resolve() == source.resolve():
                changes += ["-id", "@loader_path/" + source.name]
            else:
                pending.append(local)
                changes += ["-change", dep, "@loader_path/" + local.name]
        if changes:
            subprocess.run(["install_name_tool", *changes, target], check=True, stderr=subprocess.PIPE)
            subprocess.run(["codesign", "--force", "--sign", "-", target], check=True, stderr=subprocess.PIPE)
        cellar = source.resolve().parts
        if "Cellar" in cellar:
            package = Path(*cellar[:cellar.index("Cellar") + 3])
            for mask in ("LICENSE*", "COPYING*", "NOTICE*"):
                for notice in package.glob(mask):
                    if notice.is_file():
                        folder = dest.parent / "notices" / package.parent.name
                        folder.mkdir(exist_ok=True, parents=True)
                        shutil.copyfile(notice, folder / notice.name)
    print(f"Native programs and libraries: {len(seen)}")


if __name__ == "__main__":
    stage(Path(sys.argv[1]))
