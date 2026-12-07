"""Smoke-test the shared, synthetic-only Tianyan wire baseline (stdlib only)."""
import json
import re
from pathlib import Path

ROOT = Path(__file__).resolve().parent


def read(relative):
    return json.loads((ROOT / relative).read_text(encoding="utf-8"))


def walk(value):
    if isinstance(value, dict):
        yield value
        for child in value.values():
            yield from walk(child)
    elif isinstance(value, list):
        for child in value:
            yield from walk(child)


api = read("openapi.json")
feed = read("feed.schema.json")
fixture = read("fixtures/guangdong.synthetic.json")
assert api["servers"] == [{"url": "/api/tianyan/v1"}]
assert api["security"] == [{"BearerAuth": []}]
ops = set()
for path, methods in api["paths"].items():
    for method, operation in methods.items():
        assert method in {"get", "post"}
        operation_id = operation["operationId"]
        assert operation_id not in ops, operation_id
        ops.add(operation_id)
        path_args = {
            p["name"] for p in operation.get("parameters", [])
            if p["in"] == "path" and p["required"]
        }
        assert path_args == set(re.findall(r"{([^}]+)}", path)), path
        assert any(k.startswith("2") for k in operation["responses"]), operation_id
for entry in walk(api):
    if "$ref" in entry:
        ref = entry["$ref"]
        assert ref.startswith("#/")
        target = api
        for segment in ref[2:].split("/"):
            target = target[segment]
for p in api["paths"]["/feed"]["get"]["parameters"]:
    assert not any(word in p["name"].lower() for word in ("token", "password", "secret"))
assert "ready" in {x["properties"]["type"].get("const") for x in feed["oneOf"]}
assert "reset" in {x["properties"]["type"].get("const") for x in feed["oneOf"]}
assert all(x["regionVersion"] == fixture["fixtureVersion"] for x in fixture["taskRequests"])
assert {x["targetType"] for x in fixture["taskRequests"]} == {"VEHICLE_DEMO", "PERSON_DEMO"}
assert all(re.fullmatch(r"[VP]-[0-9]{2}", x["targetRef"]) for x in fixture["taskRequests"])
assert [x["cameraId"] for x in fixture["observations"] if "cameraId" in x] == ["A", "B", "C", "A"]
assert api["paths"]["/tasks"]["post"]["parameters"][0]["name"] == "Idempotency-Key"
print(f"Contract smoke PASS: {len(ops)} operations, SSE reset/ready, synthetic fixture A/B/C/A")
