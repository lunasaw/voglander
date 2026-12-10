#!/usr/bin/env python3
"""Read-only cluster acceptance against a caller-owned isolated Compose stack."""
import argparse
import json
import os
import subprocess
import time
from urllib.request import ProxyHandler, Request, build_opener

p = argparse.ArgumentParser()
p.add_argument("--port", type=int, required=True)
p.add_argument("--project", required=True)
p.add_argument("--compose-file", default="deploy/single-site/compose.yml")
a = p.parse_args()
if not 1024 <= a.port <= 65535 or a.port in (8080, 18080) or not a.project.startswith("vg-stock-"):
    p.error("select a dedicated vg-stock-* project and a non-production edge port")
base = f"http://127.0.0.1:{a.port}/api"
http = build_opener(ProxyHandler({}))
ids = {"zlm-product": ("北京", "beijing"), "zlm-shanghai": ("上海", "shanghai")}
bearer = None

def get(path, payload=None):
    data = json.dumps(payload).encode() if payload is not None else None
    h = {"Content-Type": "application/json"}
    if bearer is not None:
        h["Authorization"] = f"Bearer {bearer}"
    with http.open(Request(base + path, data=data, headers=h), timeout=5) as response:
        result = json.load(response)
    assert result["code"] == 0, f"application request failed: {path}, code={result['code']}"
    return result["data"]

def container(service):
    return subprocess.check_output(
        ["docker", "compose", "-p", a.project, "-f", a.compose_file, "ps", "-q", service], text=True
    ).strip()

def identity(service):
    cid = container(service)
    assert cid, f"{service}: missing actual running container"
    info = subprocess.check_output(["docker", "inspect", "--format", "{{.State.Running}} {{.Image}}", cid], text=True)
    running, image = info.split()
    assert running == "true", f"{service}: stopped"
    arch = subprocess.check_output(["docker", "image", "inspect", "--format", "{{.Os}}/{{.Architecture}}", image], text=True).strip()
    digest = subprocess.check_output(["docker", "image", "inspect", "--format", "{{.Id}}", image], text=True).strip()
    return {"container": cid, "architecture": arch, "image": digest}

primary = identity("media")
secondary = identity("media-shanghai")
isolated_lab = identity("lab-media")
host_arch = subprocess.check_output(["docker", "info", "--format", "{{.Architecture}}"], text=True).strip()
native = {"aarch64": "arm64", "x86_64": "amd64"}.get(host_arch, host_arch)
assert len({n["container"] for n in (primary, secondary, isolated_lab)}) == 3, "real media containers are not distinct"
assert primary["architecture"] == secondary["architecture"] == f"linux/{native}", "media is not native to the Docker host"

bearer = get("/auth/login", {"username": "admin", "password": os.environ["VOG_ADMIN_PASSWORD"]})["accessToken"]
assert {row["serverId"] for row in get("/api/v1/mediaNode/list")} == set(ids), "registry should show exactly the two stock production nodes"
topology = get("/api/v1/media-orchestration/topology")
assert topology["dispatchEnabled"] is False, "stock bootstrap must not enable regional dispatch"
assert topology["deviceRegions"] == {}, "stock bootstrap must not invent device assignments"
assert {k: x["region"] for k, x in topology["nodes"].items()} == {node: v[1] for node, v in ids.items()}

timestamps = {node: [] for node in ids}
deadline = time.monotonic() + 100
while time.monotonic() < deadline:
    for node, (name, _) in ids.items():
        current = get(f"/api/v1/mediaNode/getByServerId/{node}")
        assert current["name"] == name, f"wrong default localized node: {node}"
        tick = current.get("keepalive")
        if current.get("status") == 1 and isinstance(tick, int) and abs(time.time() * 1000 - tick) < 40000:
            if not timestamps[node] or tick > timestamps[node][-1]:
                timestamps[node].append(tick)
    if all(len(values) >= 3 for values in timestamps.values()):
        break
    time.sleep(2)
assert all(len(values) >= 3 for values in timestamps.values()), f"need two different fresh heartbeat advances from each native ZLM: {timestamps}"
assert {row["serverId"] for row in get("/api/v1/mediaNode/listOnline")} == set(ids)

for index, (node, container_data, expected_host) in enumerate((
    ("zlm-product", primary, "127.0.0.1"),
    ("zlm-shanghai", secondary, "media-shanghai"),
)):
    # Query the actual API from the backend container, not a fake service, retaining only nonsecret fields.
    out = subprocess.check_output(
        ["docker", "compose", "-p", a.project, "-f", a.compose_file, "exec", "-T", "backend", "sh", "-ec",
         'curl -fsS --max-time 4 --data-urlencode "secret=$VOG_ZLM_SECRET" "$1"', "probe",
         f"http://{expected_host}:18082/index/api/getServerConfig"], text=True
    )
    response = json.loads(out)
    assert response["code"] == 0 and len(response["data"]) == 1
    assert response["data"][0]["general.mediaServerId"] == node
    expected_rtc = 18000 + index
    assert int(response["data"][0]["rtc.port"]) == expected_rtc, "duplicate or invalid native RTC listen port"
    # The cluster UI's ordinary node inspection invokes these existing authenticated endpoints.
    apis = get(f"/api/v1/media-node-capabilities/{node}")
    protocols = get(f"/api/v1/media-node-capabilities/{node}/protocols")
    assert "/index/api/getServerConfig" in apis
    assert protocols["rtpReceivers"]["status"] == "available", f"{node}: ordinary cluster probe unavailable"
    print(json.dumps({"node": node, "nativeImage": container_data, "region": ids[node][1], "rtcPort": expected_rtc,
                      "heartbeatTimestampsMs": timestamps[node], "clusterApis": len(apis),
                      "rtpReceivers": protocols["rtpReceivers"]["count"]}, ensure_ascii=False))
print("PASS: two native production nodes and independent heartbeats; private lab excluded; ordinary cluster queries passed.")
