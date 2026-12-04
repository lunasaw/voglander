#!/usr/bin/env python3
"""Verify SIP dispatch and simulated device receipt in a disposable loopback stack.

Requires VOG_SIMULATOR=true, a clean SQLite/Redis, and the simulator seeded through
seed-simulator.sh. This deliberately does not accept a remote platform URL.
"""
import argparse
import json
import os
import re
import time
from pathlib import Path
from urllib.error import HTTPError
from urllib.request import ProxyHandler, Request, build_opener

BASE = "http://127.0.0.1:18181"
DEVICE = "34020000001320000011"
CHANNEL = "34020000001320000001"
LAB = "/api/v1/lab/client/"
COMMAND = "/api/v1/device-cmd/"
DEVICE_QUERY = "/api/v1/device/getPage?page=1&size=10"


def run(log, output, bye_timeout, expect_refresh):
    client = build_opener(ProxyHandler({}))
    token = None
    results = []

    def request(path, data=None, method=None):
        headers = {"Authorization": "Bearer " + token} if token else {}
        if data is not None:
            headers["Content-Type"] = "application/json"
        wire = None if data is None else json.dumps(data).encode("utf-8")
        with client.open(Request(BASE + path, data=wire, headers=headers, method=method), timeout=25) as r:
            body = json.load(r)
        if body.get("code") != 0 or body.get("data") is False:
            raise AssertionError(body.get("msg", str(body.get("code"))))
        return body.get("data")

    assert os.environ.get("VOG_SIMULATOR", "").lower() == "true", "requires disposable simulator"
    token = request("/auth/login", {"username": "admin", "password": os.environ["VOG_ADMIN_PASSWORD"]})["accessToken"]
    cfg = request(LAB + "config")
    assert cfg.get("clientId") == DEVICE, "requires the built-in acceptance device"
    device = {"deviceId": DEVICE}
    channel = {**device, "channelId": CHANNEL}

    def log_offset():
        return log.stat().st_size

    def log_assert(offset, expected, timeout=8):
        limit = time.monotonic() + timeout
        while time.monotonic() < limit:
            with log.open("rb") as stream:
                stream.seek(offset)
                tail = stream.read().decode("utf-8", errors="replace")
            for line in tail.splitlines():
                if expected.search(line):
                    return line
            time.sleep(.1)
        raise AssertionError("No evidence matching " + expected.pattern)

    def run_case(name, action, level):
        try:
            action()
            results.append({"item": name, "status": "pass", "evidence": level})
            print("PASS", name, "-", level, flush=True)
        except (AssertionError, HTTPError, TimeoutError) as err:
            # No request URLs or passwords are emitted into report evidence.
            results.append({"item": name, "status": "fail", "error": str(err)[:220]})
            print("FAIL", name, "-", str(err)[:220], flush=True)

    def trace_command(path, body, out_type=None, in_type=None, fields=None):
        offset = log_offset()
        request(path, body)
        if out_type:
            log_assert(offset, re.compile(r"\[SIP-SEND\].*type=" + re.escape(out_type) + r"\b"))
        if in_type:
            line = log_assert(offset, re.compile(r"\[SIP-RECV\].*type=" + re.escape(in_type) + r"\b"))
            for field, expected in (fields or {}).items():
                assert '"' + field + '":"' + expected + '"' in line, field + " did not match the device response"

    # The real SIP stack emits platform-received evidence; API success alone is not acceptance.
    run_case("上行 REGISTER / Digest / 在线", lambda: trace_command(
        LAB + "register", {"expires": 3600}, in_type="gb28181.Lifecycle.Register"), "平台 SIP 接收事件")
    run_case("上行 Keepalive", lambda: trace_command(
        LAB + "keepalive", {}, in_type="gb28181.Notify.Keepalive"), "平台 SIP 接收事件")
    run_case("上行主动 Catalog", lambda: trace_command(
        LAB + "catalog/push", {"channelCount": 1, "catalogName": "FFmpeg-"}, in_type="gb28181.Response.Catalog"), "平台 SIP 接收事件")
    run_case("上行主动 DeviceInfo", lambda: trace_command(
        LAB + "device-info/push", {"manufacturer": "FFmpeg", "model": "Acceptance", "firmware": "fixture"},
        in_type="gb28181.Response.DeviceInfo"), "平台 SIP 接收主动设备信息")
    run_case("上行 Alarm", lambda: trace_command(
        LAB + "alarm/push", {"channelId": CHANNEL, "alarmType": 1, "priority": 1}, in_type="gb28181.Notify.Alarm"), "平台 SIP 接收事件")

    queries = [
        ("Catalog", "query-catalog", "Query.Catalog", "Response.Catalog", {}),
        ("DeviceInfo", "query-info", "Query.DeviceInfo", "Response.DeviceInfo", {}),
        ("DeviceStatus", "query-status", "Query.DeviceStatus", "Response.DeviceStatus", {}),
        ("PresetQuery", "query-preset", "Query.PresetQuery", "Response.PresetQuery", {}),
        ("MobilePosition", "query-mobile-position", "Query.MobilePosition", "Notify.MobilePosition", {"interval": "5"}),
        ("AlarmQuery", "alarm/query", "Query.AlarmQuery", "Notify.Alarm", {
            "startTime": int(time.time() * 1000) - 60_000, "endTime": int(time.time() * 1000),
            "startPriority": "1", "endPriority": "4", "alarmMethod": "0", "alarmType": "0",
        }),
        ("RecordInfo", "record", "Query.RecordInfo", "Response.RecordInfo", {
            "startTime": 1767257940000, "endTime": 1767258060000,
        }),
        ("ConfigDownload", "config/download", "Config.ConfigDownload", "Response.Config", {"configType": "BasicParam"}),
    ]
    for label, route, sending, receiving, extras in queries:
        fields = {"deviceId": DEVICE} if label == "ConfigDownload" else {}
        run_case("下行 " + label, lambda: trace_command(
            COMMAND + route, {**device, **extras}, "gb28181." + sending, "gb28181." + receiving, fields),
            "SIP 下发 + 平台收到业务回包")

    def observed_control(path, body, key, predicate):
        request(path, body)
        limit = time.monotonic() + 6
        while time.monotonic() < limit:
            state = request(LAB + "commands/status")
            seen = state.get(key) or {}
            if predicate(seen) and seen.get("sequence", 0) > prior.get(key, {}).get("sequence", 0):
                prior[key] = seen
                return
            time.sleep(.08)
        raise AssertionError("simulated device did not apply " + key)

    prior = request(LAB + "commands/status")
    run_case("下行 PTZ LEFT", lambda: observed_control(
        "/api/v1/ptz/control", {**channel, "command": "LEFT", "speed": 32}, "ptz",
        lambda v: (v.get("parsed") or {}).get("direction") == "LEFT" and v.get("moving") is True), "设备模拟器解码真实 PTZ 命令")
    run_case("下行 PTZ STOP", lambda: observed_control(
        "/api/v1/ptz/stop", channel, "ptz",
        lambda v: (v.get("parsed") or {}).get("direction") == "STOP" and (v.get("parsed") or {}).get("speed") == 0
        and v.get("moving") is False),
        "设备模拟器收到零速度 STOP，非仅 HTTP 成功")
    for verb, expected in [("start", "record"), ("stop", "stoprecord")]:
        run_case("下行设备录像 " + verb, lambda: observed_control(
            COMMAND + "record/" + verb, device, "record", lambda v: v.get("recordCmd", "").lower() == expected and v.get("recording") is (verb == "start")),
            "设备模拟器收到 Record / StopRecord；非云端录像")
    run_case("下行 AlarmReset", lambda: observed_control(
        COMMAND + "alarm/control", {**device, "alarmMethod": "1", "alarmType": "1"}, "alarmreset", lambda _: True),
        "设备模拟器接收，未测试实际报警硬件")
    run_case("下行配置 BasicParam", lambda: observed_control(
        COMMAND + "config/set", {**device, "name": "Acceptance Camera", "expiration": "3600",
                               "heartBeatInterval": "13", "heartBeatCount": "4"},
        "config", lambda v: (v.get("basicParam") or {}).get("name") == "Acceptance Camera"),
        "设备模拟器保存配置字段")
    run_case("下行 TeleBoot", lambda: observed_control(
        COMMAND + "reboot", device, "reboot", lambda _: True),
        "设备模拟器接收到重启；未重启真实系统")
    run_case("下行 Broadcast 通知", lambda: observed_control(
        COMMAND + "broadcast", device, "broadcast", lambda _: True),
        "设备模拟器收到广播通知；非音频播放验收")

    for sub, label, notice in [
        ("CATALOG", "目录", None),
        ("MOBILE_POSITION", "位置", "Notify.MobilePosition"),
        ("ALARM", "告警", None),
    ]:
        def start_subscription():
            offset = log_offset()
            endpoint = "/api/v1/device/subscription/toggle"
            request(endpoint, {**device, "type": sub, "enabled": True}, "PUT")
            log_assert(offset, re.compile("Lab 收到" + label + "订阅.*expires=[1-9]"))
            wire_type = {"CATALOG": "Catalog", "MOBILE_POSITION": "MobilePosition", "ALARM": "Alarm"}[sub]
            sent = log_assert(offset, re.compile(r"\[SIP-SEND\].*type=gb28181\.Subscribe\." + wire_type))
            call = re.search(r"callId=([^, ]+)", sent)
            assert call, "SUBSCRIBE missing Call-ID"
            log_assert(offset, re.compile(r"\[SIP-RECV\].*type=gb28181\.Response\.Subscribe.*callId="
                                          + re.escape(call.group(1)) + r".*statusCode.*200"))
            if notice:
                log_assert(offset, re.compile(r"\[SIP-RECV\].*type=gb28181\." + re.escape(notice)))

        def stop_subscription():
            offset = log_offset()
            endpoint = "/api/v1/device/subscription/toggle"
            request(endpoint, {**device, "type": sub, "enabled": False}, "PUT")
            log_assert(offset, re.compile("Lab 收到" + label + r"订阅.*expires=0\b"))

        run_case("下行订阅建立 " + sub, start_subscription, "模拟端实际收到 SUBSCRIBE，平台收到 200")
        run_case("下行同对话退订 " + sub, stop_subscription, "模拟端实际收到 Expires:0")

    def check_refresh():
        endpoint = "/api/v1/device/subscription/toggle"
        offset = log_offset()
        request(endpoint, {**device, "type": "MOBILE_POSITION", "enabled": True}, "PUT")
        try:
            log_assert(offset, re.compile(r"\[SIP-SEND\].*type=gb28181\.Subscribe\.Refresh\b"), timeout=15)
            limit = time.monotonic() + 7
            while time.monotonic() < limit:
                with log.open("rb") as stream:
                    stream.seek(offset)
                    lines = stream.read().decode(errors="replace").splitlines()
                if sum(bool(re.search(r"Lab 收到位置订阅.*expires=[1-9]", line)) for line in lines) >= 2:
                    return
                time.sleep(.12)
            raise AssertionError("device did not receive refreshed SUBSCRIBE")
        finally:
            try:
                request(endpoint, {**device, "type": "MOBILE_POSITION", "enabled": False}, "PUT")
            except AssertionError:
                # An already-reported unsubscribe failure must not mask the refresh result.
                pass

    if expect_refresh:
        run_case("下行续订 SUBSCRIBE Refresh", check_refresh, "平台发 Refresh 且模拟端实际接到第二个建立/续订请求")
    else:
        results.append({"item": "续订 SUBSCRIBE Refresh", "status": "unit_only",
                        "evidence": "覆盖模拟订阅过期定时器替换；未启用原生加速续订参数"})

    # Use a separate acceptance channel so an ongoing live probe cannot fake a new INVITE.
    second = {**device, "channelId": "34020000001320000002"}
    sessions = {}
    calls = {}

    def media_start(label, route, setup):
        request(LAB + "catalog/push", {"channelCount": 2, "catalogName": "FFmpeg-"})
        time.sleep(.4)
        offset = log_offset()
        data = request(route, {**second, **setup})
        assert data and data.get("streamId"), "no negotiated media session"
        sessions[label] = data["streamId"]
        invited = log_assert(offset, re.compile(r"\[SIP-RECV\].*type=gb28181\.Session\.InviteOk\b"))
        ack = log_assert(offset, re.compile(r"发送 ACK 响应"))
        peer = re.search(r"callId=([^, ]+)", invited)
        assert peer and peer.group(1) in ack, "ACK did not match the accepted INVITE Call-ID"
        calls[label] = peer.group(1)

    run_case("下行 Play INVITE / ACK", lambda: media_start(
        "live", "/api/v1/live/start", {}),
        "独立模拟通道：平台收 INVITE 200，发送同一 Call-ID 的 ACK")
    if "live" in sessions:
        run_case("停止实时会话 API", lambda: request(
            "/api/v1/live/stop", {"streamId": sessions["live"]}),
            "平台收到停止；真实 BYE 单独确认")

    run_case("下行 Playback INVITE / ACK", lambda: media_start(
        "playback", "/api/v1/playback/start",
        {"startTime": "2026-01-01T09:00:00", "endTime": "2026-01-01T09:00:30"}),
        "独立模拟通道：回放邀请应答与 ACK")

    if "playback" in sessions:
        for label, action, method in [("暂停", "PLAY_RESUME", "PAUSE"), ("继续", "PLAY_NOW", "PLAY")]:
            run_case("下行回放 INFO " + label, lambda: observed_control(
                "/api/v1/playback/control", {"streamId": sessions["playback"], "action": action},
                "playback", lambda v: v.get("method") == method),
                "模拟端解析 MANSRTSP INFO；本项不主张验证帧级暂停")
        playback_payload = {"streamId": sessions["playback"]}
        run_case("下行回放 INFO 跳转", lambda: observed_control(
            "/api/v1/playback/control", {**playback_payload, "action": "PLAY_RANGE", "param": "10"},
            "playback", lambda v: v.get("method") == "PLAY" and bool(re.search(r"(^|[= ])10(?:[. ]|[-]|$)", str(v.get("range", ""))))),
            "模拟端解析到 MANSRTSP Range")
        run_case("下行回放 INFO 倍速", lambda: observed_control(
            "/api/v1/playback/control", {**playback_payload, "action": "PLAY_SPEED", "param": "2"},
            "playback", lambda v: v.get("method") == "PLAY" and str(v.get("scale", "")) in ("2", "2.0", "2.00", "2.000000")),
            "模拟端解析到 MANSRTSP Scale 2")
        offset = log_offset()
        run_case("停止设备录像回放 API", lambda: request(
            "/api/v1/playback/stop", {"streamId": sessions["playback"]}),
            "平台收到停止；真实 BYE 单独确认")
        if bye_timeout:
            def verify_bye_and_cleanup():
                call = re.escape(calls["playback"])
                matched = log_assert(offset, re.compile(r"(Lab 收到 BYE|sendBye 失败).*callId=" + call),
                                     timeout=bye_timeout)
                assert "Lab 收到 BYE" in matched, "平台在 SIP SDK 报未确认对话时无法向模拟端发送 BYE"

            run_case("下行回放 BYE 到设备", verify_bye_and_cleanup, "同一回放 Call-ID 的设备侧 BYE")
            for kind, sid in sessions.items():
                run_case("媒体资源回收 " + kind, lambda: log_assert(
                    offset, re.compile(r"关流完成, streamId=" + re.escape(sid) + r"\b"), timeout=8),
                    "平台日志显示该流已经回收；不能代替设备 BYE")
        else:
            results.append({"item": "下行 BYE 到设备", "status": "unverified",
                            "evidence": "未传 --bye-timeout；延迟回收不等于 BYE 已到模拟端"})
    else:
        results.append({"item": "回放 INFO / BYE", "status": "blocked", "evidence": "回放会话未建立"})

    # Device control acceptance also runs in separate JVMs (preset-guard-independent.py).
    for action in ("SET", "GOTO", "DEL"):
        run_case("下行预置位 " + action, lambda: observed_control(
            "/api/v1/ptz/preset", {**channel, "action": action, "presetId": 7}, "preset",
            lambda v: v.get("action") == action and v.get("channelId") == CHANNEL
            and v.get("presetId") == 7 and v.get("applied") is True
            and (7 in v.get("presetIds", [])) == (action != "DEL")
            and (v.get("activePreset") == 7) == (action == "GOTO")),
            "设备模拟器确实应用通道预置位")
    for armed in (True, False):
        run_case("下行布防" if armed else "下行撤防", lambda: observed_control(
            COMMAND + "guard", {**device, "armed": armed}, "guard",
            lambda v: v.get("armed") is armed and v.get("channelId") == DEVICE),
            "设备模拟器收到布撤防并报告对应状态")

    def observe_lifecycle(action, expires, online):
        offset = log_offset()
        request(LAB + action, {} if expires is None else {"expires": expires})
        expected = "Online" if online else "(?:Unregister|Offline)"
        log_assert(offset, re.compile(r"\[SIP-RECV\].*type=gb28181\.Lifecycle\." + expected + r"\b"))
        limit = time.monotonic() + 8
        while time.monotonic() < limit:
            page = request(DEVICE_QUERY, device)
            row = next((entry for entry in page.get("items", []) if entry.get("deviceId") == DEVICE), None)
            if bool(row and row.get("status") == 1) is online:
                return
            time.sleep(.15)
        raise AssertionError("平台设备状态未完成切换")

    run_case("上行注销", lambda: observe_lifecycle("unregister", None, False), "平台 SIP 注销 + 设备离线")
    run_case("上行重注册", lambda: observe_lifecycle("register", 3600, True), "平台 SIP 上线 + 设备恢复在线")
    output.write_text(json.dumps(results, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    return 1 if any(row["status"] in {"fail", "blocked"} for row in results) else (
        0 if all(row["status"] == "pass" for row in results) else 2)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--log", required=True, type=Path, help="isolated backend log")
    parser.add_argument("--output", required=True, type=Path, help="JSON result")
    parser.add_argument("--bye-timeout", type=float, default=0,
                        help="seconds to observe deferred BYE; 0 records unverified")
    parser.add_argument("--expect-refresh", action="store_true",
                        help="require wire refresh; run lab with default-expires=60 and refresh-interval-ms=1000")
    args = parser.parse_args()
    raise SystemExit(run(args.log, args.output, args.bye_timeout, args.expect_refresh))
