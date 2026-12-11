"""Reviewed deterministic CPU fixture, not a real model or GPU workload."""
import argparse
import json
from pathlib import Path

parser = argparse.ArgumentParser()
parser.add_argument("--positive", required=True, type=Path)
parser.add_argument("--negative", required=True, type=Path)
args = parser.parse_args()

def events(path):
    values = json.loads(path.read_text(encoding="utf-8"))
    if not isinstance(values, list) or not all(type(x) is int and 0 <= x <= 255 for x in values):
        raise ValueError("expected a synthetic 8-bit signal")
    return [{"detectionType": "fixture.bright-span", "brightSamples": count}] if (count := sum(x >= 200 for x in values)) >= 2 else []

print(json.dumps({"positive": events(args.positive), "negative": events(args.negative)}))
