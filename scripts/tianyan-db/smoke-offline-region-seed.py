#!/usr/bin/env python3
"""Validate the shipped hand-selected seed, without AMap, API keys, or network I/O."""
import hashlib
import json
import re
from collections import Counter
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
SEED = ROOT / "voglander-service/src/main/resources/tianyan/regions/offline-seed-v1.json"
EXPECTED_SHA256 = "7d5371bc4b3e9017c24584faa476b99ae96dad7e1bec941e3e0b5095c9e5604e"


def unique_object(pairs):
    result = {}
    for key, value in pairs:
        assert key not in result, f"duplicate JSON key {key}"
        result[key] = value
    return result


def main():
    raw = SEED.read_bytes()
    assert hashlib.sha256(raw).hexdigest() == EXPECTED_SHA256
    catalog = json.loads(raw.decode("utf-8"), object_pairs_hook=unique_object)
    assert set(catalog) == {"version", "asOf", "publicationUri", "reuseReference", "regions"}
    assert catalog["version"] == "offline-seed-v1"
    assert all(catalog[field].startswith("https://") for field in ("publicationUri", "reuseReference"))
    rows = catalog["regions"]
    assert Counter(row["level"] for row in rows) == {"PROVINCE": 4, "CITY": 3, "DISTRICT": 15}
    index = {row["code"]: row for row in rows}
    assert len(index) == len(rows)
    assert list(index) == sorted(index.keys())
    for code, row in index.items():
        assert re.fullmatch(r"[0-9]{6}", code)
        assert row["label"] and set(row) <= {
            "code", "parentCode", "level", "label", "municipality", "directDistricts",
        }
        if row["level"] == "PROVINCE":
            assert row["parentCode"] is None and code.endswith("0000")
        else:
            parent = index[row["parentCode"]]
            assert parent["code"][:2] == code[:2]
            if row["level"] == "CITY":
                assert parent["level"] == "PROVINCE" and code.endswith("00")
            else:
                assert (
                    (parent["level"] == "CITY" and parent["code"][:4] == code[:4])
                    or (parent.get("municipality") is True)
                    or (parent.get("directDistricts") is True and code[2:4] == "90")
                )

    def path(code):
        first = index[code]
        return path(first["parentCode"]) + [code] if first["parentCode"] else [code]

    assert path("440106") == ["440000", "440100", "440106"]
    assert path("440305") == ["440000", "440300", "440305"]
    assert path("440604") == ["440000", "440600", "440604"]
    assert path("310115") == ["310000", "310115"]
    assert path("110105") == ["110000", "110105"]
    assert path("469001") == ["460000", "469001"]
    for omitted in ("100000", "310100", "310115005", "440301", "469000", "810000", "999999"):
        assert omitted not in index
    print("offline-seed-v1: 22 rows, canonical paths and SHA-256 verified (no network or key)")


if __name__ == "__main__":
    main()
