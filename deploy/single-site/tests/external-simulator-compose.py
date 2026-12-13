#!/usr/bin/env python3
"""Render the stack without starting containers or reading any real .env."""
import json
import os
from pathlib import Path
import shlex
import subprocess
import tempfile

root = Path(__file__).resolve().parents[1]
compose = shlex.split(os.getenv("DOCKER_COMPOSE", "docker compose"))
marker = "34020000001320000190"
with tempfile.TemporaryDirectory() as tmp:
    tmp = Path(tmp)
    (tmp / "empty.env").touch()
    (tmp / "test-sip").write_text("local-compose-render-test-only")
    env = dict(os.environ, VOG_MEDIA_IP="192.0.2.2", VOG_DEVICE_BIND="0.0.0.0",
               VOG_EDGE_BIND="0.0.0.0", VOG_ZLM_SECRET="not-a-real-secret",
               VOG_ADMIN_PASSWORD="not-a-real-secret", VOG_JWT_SECRET="not-a-real-secret",
               VOG_EXTERNAL_SIM_SIP_PASSWORD_FILE=str(tmp / "test-sip"))
    cmd = compose + ["--env-file", str(tmp / "empty.env"), "-f", "compose.yml"]
    def render(files=()):
        return json.loads(subprocess.check_output(cmd + list(files) + ["config", "--format", "json"],
                                                 cwd=root, env=env))
    original = render()
    assert "external-simulator" not in original["services"]
    assert original["services"]["backend"]["environment"]["VOG_MEDIA_IP"] == "192.0.2.2"
    addon = ("-f", "compose.external-simulator.yml")
    merged = render(addon)
    services = merged["services"]
    sim, backend = services["external-simulator"], services["backend"]
    assert sim["network_mode"] == backend["network_mode"] == "service:media"
    assert sim["depends_on"]["backend"]["condition"] == "service_healthy"
    assert not sim.get("ports") and not sim.get("volumes")
    assert sim["build"].get("additional_contexts") == {"voglander_runtime": "service:backend"}, \
        "external simulator must reuse the Compose backend runtime"
    dockerfile = (root / "Dockerfile.external-simulator").read_text()
    assert "FROM voglander_runtime" in dockerfile and "apt-get" not in dockerfile
    assert sim["environment"]["DEVICE_SIMULATOR_UPSTREAM"] == "127.0.0.1"
    assert sim["command"] == [marker, "5060", "31000", "32090"]
    assert sim["environment"]["DEVICE_SIMULATOR_RTP_RECEIVER_MAX"] == "31063"
    assert backend["environment"]["VOG_MEDIA_IP"] == services["media"]["environment"]["VOG_MEDIA_IP"] == "127.0.0.1"
    props = json.loads(backend["environment"]["SPRING_APPLICATION_JSON"])
    assert props["local"]["sip"]["client"]["port"] == 5060
    assert props["sip"]["server"]["listen-ip"] == "127.0.0.1"
    assert props["sip"]["server"]["require-registration-password"] is True
    assert backend["environment"]["SPRING_CONFIG_IMPORT"] == "configtree:/run/secrets/"
    assert backend["secrets"][0]["target"] == "sip.server.password"
    assert backend["environment"]["VOG_SIMULATOR"] == "false"
    assert backend["environment"]["VOG_CLOUD_RECORDINGS_ENABLED"] == "false"
    assert backend["environment"]["VOG_BOOTSTRAP_STOCK_MEDIA_CLUSTER"] == "false"
    assert not any(services[x].get("ports") for x in ("media", "media-shanghai"))
    assert all(p["host_ip"] == "127.0.0.1" for p in services["frontend"]["ports"])
    assert merged["networks"]["default"]["internal"]
    assert backend["secrets"][0]["source"] == sim["secrets"][0]["source"]
    assert services["lab-backend"] == original["services"]["lab-backend"]
    print("base unchanged; external simulator overlay matches the isolated topology")
