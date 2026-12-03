#!/usr/bin/env python3
"""Exercise authenticated platform commands against a separate loopback Lab device."""
import json
import os
import time
from urllib.error import HTTPError
from urllib.request import Request, ProxyHandler, build_opener

DEVICE = "34020000001320000011"
CHANNEL = "34020000001320000001"
SERVER = "34020000002000000001"
PARENT = "http://127.0.0.1:28181"
LAB = "http://127.0.0.1:28182"
API = "/api/v1/"
opener = build_opener(ProxyHandler({}))

def call(base, path, payload=None, token=None, good=True):
    headers = {"Content-Type": "application/json"}
    if token:
        headers["Authorization"] = "Bearer " + token
    data = None if payload is None else json.dumps(payload).encode()
    try:
        with opener.open(Request(base + path, headers=headers, data=data), timeout=10) as response:
            reply = json.load(response)
    except HTTPError as err:
        if not good and err.code in (400, 401, 403, 404):
            return None
        raise
    ok = reply.get("code") == 0 and reply.get("data") is not False
    assert ok == good, (path, reply.get("code"), reply.get("msg"))
    return reply.get("data")

def wait(func, limit=12):
    end = time.monotonic() + limit
    while time.monotonic() < end:
        result = func()
        if result:
            return result
        time.sleep(.2)
    raise AssertionError("device state not observed before timeout")

def main():
    credentials = {"username": "admin", "password": os.environ["VOG_ADMIN_PASSWORD"]}
    parent_token = call(PARENT, "/auth/login", credentials)["accessToken"]
    lab_token = call(LAB, "/auth/login", credentials)["accessToken"]
    def platform(path, payload, good=True):
        return call(PARENT, API + path, payload, parent_token, good)
    def lab(path, payload=None):
        return call(LAB, API + "lab/client/" + path, payload, lab_token)
    assert lab("config")["clientId"] == DEVICE
    lab("register", {"expires": 3600, "serverIp": "127.0.0.1", "serverPort": 15060,
                     "serverId": SERVER, "transport": "UDP"})
    time.sleep(2)
    lab("catalog/push", {"channelCount": 1, "catalogName": "Acceptance "})
    time.sleep(2)

    def observed(key, payload, path, expect):
        before = (lab("commands/status").get(key) or {}).get("sequence", 0)
        platform(path, payload)
        def applied():
            val = lab("commands/status").get(key) or {}
            return val if val.get("sequence", 0) > before else None
        val = wait(applied)
        assert expect(val), (path, val)
        print(json.dumps({"action": payload.get("action", payload.get("armed")), "kind": key,
                          "channel": val.get("channelId"), "sequence": val["sequence"],
                          "applied": True}, ensure_ascii=False), flush=True)

    preset = {"deviceId": DEVICE, "channelId": CHANNEL, "presetId": 7}
    call(PARENT, API + "ptz/preset", {**preset, "action": "SET"}, good=False)
    platform("ptz/preset", {**preset, "channelId": "34020000001320009999", "action": "SET"}, good=False)
    platform("ptz/preset", {**preset, "presetId": 0, "action": "SET"}, good=False)
    platform("ptz/preset", {**preset, "action": "MOVE"}, good=False)
    for action in ["SET", "GOTO", "DEL"]:
        observed("preset", {**preset, "action": action}, "ptz/preset",
                 lambda v: v.get("channelId") == CHANNEL and v.get("presetId") == 7
                 and v.get("action") == action and v.get("applied") is True
                 and (7 in v.get("presetIds", [])) == (action != "DEL")
                 and (v.get("activePreset") == 7) == (action == "GOTO"))
    for armed in [True, False]:
        observed("guard", {"deviceId": DEVICE, "armed": armed}, "device-cmd/guard",
                 lambda v: v.get("armed") is armed and v.get("channelId") == DEVICE)

if __name__ == "__main__":
    main()
