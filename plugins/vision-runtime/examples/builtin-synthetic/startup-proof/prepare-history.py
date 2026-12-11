"""Test-only staging for the exact reviewed synthetic #165 inputs."""
import argparse
from pathlib import Path

p = argparse.ArgumentParser(description=__doc__)
p.add_argument("reviewed_fixture",type=Path)
p.add_argument("fresh_staging",type=Path)
a = p.parse_args()
a.fresh_staging.mkdir(mode=0o755)
for case in ("valid","one-missing","no-report","bad-media","bad-report"):
    dest = a.fresh_staging/case
    dest.mkdir(mode=0o755)
    for name in ("person.mp4","person.ts","face.mp4","face.ts","video-result.json"):
        if (case,name) in {("one-missing","face.ts"),("no-report","video-result.json")}:
            continue
        data = (a.reviewed_fixture/name).read_bytes()
        if (case,name) in {("bad-media","face.ts"),("bad-report","video-result.json")}:
            data = bytes([data[0]^1])+data[1:]
        (dest/name).write_bytes(data)
