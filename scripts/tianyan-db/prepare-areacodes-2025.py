"""Offline adapter for one pinned, CC0 county-or-higher snapshot; does not fetch data."""
import argparse
import hashlib
import json
import re
from collections import Counter
from pathlib import Path

SOURCE_SHA = "73520f533c8e3f1aadb3bb55166656a491fb1e7703b2e2172e5694ec8845bab0"
SOURCE_REPO = "https://github.com/yescallop/areacodes"
SOURCE_COMMIT = "e2c2b2e1fb4ce1fb76e879aa0b80e229adaf950c"
MUNICIPALITIES = {"110000", "120000", "310000", "500000"}
PROVINCE_DIRECT = {"410000", "420000", "460000", "650000"}


def convert(data):
    if hashlib.sha256(data).hexdigest() != SOURCE_SHA:
        raise ValueError("input is not the pinned 2025 county-or-higher snapshot")
    labels = {}
    for line in data.decode("utf-8").splitlines():
        m = re.fullmatch(r"([0-9]{6}) ([^\x00-\x1f]+)", line)
        if not m or m[1] in labels:
            raise ValueError("invalid row or duplicate code")
        labels[m[1]] = m[2]
    rows = []
    for code, label in sorted(labels.items()):
        province = code[:2] + "0000"
        city = code[:4] + "00"
        row = dict(code=code, parentCode=None, level="PROVINCE", label=label)
        if code == province:
            if code in MUNICIPALITIES:
                row["municipality"] = True
            elif code in PROVINCE_DIRECT:
                row["directDistricts"] = True
        elif code == city:
            row.update(parentCode=province, level="CITY")
        elif city in labels:
            row.update(parentCode=city, level="DISTRICT")
        elif province in MUNICIPALITIES or (province in PROVINCE_DIRECT and code[2:4] == "90"):
            row.update(parentCode=province, level="DISTRICT")
        else:
            raise ValueError(f"unreviewed county parent: {code}")
        if row["parentCode"] is not None and row["parentCode"] not in labels:
            raise ValueError(f"missing parent for {code}")
        rows.append(row)
    if Counter(r["level"] for r in rows) != {"PROVINCE": 34, "CITY": 333, "DISTRICT": 2845}:
        raise ValueError("unexpected hierarchy dimensions")
    if sum(r["level"] == "DISTRICT" and r["parentCode"] in PROVINCE_DIRECT for r in rows) != 32:
        raise ValueError("unexpected province-administered county count")
    return dict(version="areacodes-2025-cc0", asOf="2025-12-31",
                publicationUri="https://dmfw.mca.gov.cn/XzqhVersionPublish.html",
                reuseReference=f"{SOURCE_REPO}/blob/{SOURCE_COMMIT}/LICENSE", regions=rows)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("snapshot", type=Path)
    parser.add_argument("output", type=Path)
    args = parser.parse_args()
    document = convert(args.snapshot.read_bytes())
    with args.output.open("x", encoding="utf-8") as output:
        output.write(json.dumps(document, ensure_ascii=False, indent=2) + "\n")
    print(f"{len(document['regions'])} regions, SHA-256 {hashlib.sha256(args.output.read_bytes()).hexdigest()}")
