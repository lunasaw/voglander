#!/usr/bin/env python3
"""Controlled same-host runtime worker for the vision.v1 job envelope.

The worker accepts only a length-prefixed JSON frame on an owner-only Unix
socket. Asset bytes are delivered by the Java transport after AssetReadClient
has checked READY state and the opaque grant. This process never opens paths,
URLs, sockets, commands, or secrets supplied by a job.
"""
import argparse
import base64
import io
import hashlib
import json
import math
import os
import socket
import stat
import struct
import time
from datetime import datetime, timezone

PROTOCOL = "voglander.vision.runtime.v1"
MAX_FRAME = 16 * 1024 * 1024
MAX_IMAGE_BYTES = 10 * 1024 * 1024
PLUGIN_ID = "lunasaw.yolo-person"
PLUGIN_VERSION = "1.0.0"
PLUGIN_PROFILE = "py311-cpu"
INSTANCE_ID = "yolo-person-default"
ACCELERATOR = "cpu"
MODEL_PATH = None
HEX = set("0123456789abcdef")
_MODEL_CACHE = {}


class Rejected(Exception):
    pass


def _json(data):
    def pairs(items):
        result = {}
        for key, value in items:
            if key in result:
                raise Rejected("PROTOCOL_INVALID")
            result[key] = value
        return result
    try:
        return json.loads(data.decode("utf-8"), object_pairs_hook=pairs, parse_constant=lambda _: (_ for _ in ()).throw(Rejected("PROTOCOL_INVALID")))
    except (UnicodeError, ValueError, RecursionError):
        raise Rejected("PROTOCOL_INVALID")


def _sha(value):
    return isinstance(value, str) and len(value) == 64 and set(value) <= HEX


def _id(value):
    return isinstance(value, str) and 1 <= len(value) <= 128 and all(c.isalnum() or c in "_.-" for c in value)


def _safe_document(value, key="", depth=0):
    if depth > 16:
        raise Rejected("PROTOCOL_INVALID")
    if isinstance(value, dict):
        for name, item in value.items():
            if not isinstance(name, str) or name.lower() in {"secret", "password", "rediskey", "command", "url", "path"}:
                raise Rejected("PROTOCOL_INVALID")
            _safe_document(item, name, depth + 1)
    elif isinstance(value, list):
        for item in value:
            _safe_document(item, key, depth + 1)
    elif isinstance(value, str):
        if "\x00" in value or "://" in value or value.startswith(("/", "\\", "~")) or ".." in value:
            raise Rejected("PROTOCOL_INVALID")
    elif value is None or isinstance(value, (bool, int)):
        return
    elif isinstance(value, float) and math.isfinite(value):
        return
    else:
        raise Rejected("PROTOCOL_INVALID")


def _require(condition, code="PROTOCOL_INVALID"):
    if not condition:
        raise Rejected(code)


def validate(job, expected=None):
    _require(isinstance(job, dict))
    keys = {"protocol", "jobId", "taskId", "executionId", "attempt", "frameId", "observedAt", "fencingToken",
            "source", "orchestration", "plugin", "input", "params", "deadlineAt"}
    _require(set(job) == keys)
    _require(job["protocol"] == PROTOCOL and all(_id(job[x]) for x in ("jobId", "taskId", "executionId", "frameId")))
    _require(type(job["attempt"]) is int and job["attempt"] >= 1 and type(job["fencingToken"]) is int and job["fencingToken"] >= 1)
    plugin = job["plugin"]
    _require(isinstance(plugin, dict) and set(plugin) == {"id", "instanceId", "version", "bundleSha256", "profile", "modelAsset"})
    _require(plugin["id"] == PLUGIN_ID and plugin["instanceId"] == INSTANCE_ID and plugin["version"] == PLUGIN_VERSION
             and plugin["profile"] == PLUGIN_PROFILE and _sha(plugin["bundleSha256"]))
    model = plugin["modelAsset"]
    _require(isinstance(model, dict) and set(model) == {"id", "sha256"} and _id(model["id"]) and _sha(model["sha256"]))
    if expected:
        for key, value in expected.items():
            _require(plugin.get(key) == value, "PLUGIN_PIN_INVALID")
    image = job["input"]
    _require(isinstance(image, dict) and set(image) == {"image"})
    image = image["image"]
    _require(isinstance(image, dict) and set(image) == {"imageAssetRef", "readGrant", "expiresAt", "sha256", "contentType", "bytesBase64"})
    _require(_id(image["imageAssetRef"]) and _id(image["readGrant"]) and _sha(image["sha256"]) and isinstance(image["contentType"], str))
    try:
        raw = base64.b64decode(image["bytesBase64"], validate=True)
    except (ValueError, TypeError):
        raise Rejected("ASSET_READ_FAILED")
    _require(0 < len(raw) <= MAX_IMAGE_BYTES, "ASSET_READ_FAILED")
    _require(hashlib.sha256(raw).hexdigest() == image["sha256"], "ASSET_READ_FAILED")
    params = job["params"]
    _require(isinstance(params, dict) and set(params) == {"confidenceMin"} and isinstance(params["confidenceMin"], (float, int))
             and math.isfinite(float(params["confidenceMin"])) and 0 <= float(params["confidenceMin"]) <= 1)
    _safe_document(job["source"]); _safe_document(job["orchestration"]); _safe_document(params)
    try:
        expires = datetime.fromisoformat(image["expiresAt"].replace("Z", "+00:00"))
        deadline = datetime.fromisoformat(job["deadlineAt"].replace("Z", "+00:00"))
        observed = datetime.fromisoformat(job["observedAt"].replace("Z", "+00:00"))
    except (ValueError, TypeError):
        raise Rejected("PROTOCOL_INVALID")
    now = datetime.now(timezone.utc)
    _require(expires > now, "GRANT_EXPIRED")
    _require(deadline.timestamp() > now.timestamp(), "TIMEOUT")
    return raw, image["imageAssetRef"], observed


def execute(job, expected=None):
    raw, asset_ref, observed = validate(job, expected)
    plugin = job["plugin"]
    cache_key = (plugin["id"], plugin["instanceId"], plugin["version"], plugin["bundleSha256"], plugin["profile"], plugin["modelAsset"]["sha256"])
    # The cache represents one reviewed model instance across frames. Loading is deliberately outside frame code.
    model = _MODEL_CACHE.get(cache_key)
    if ACCELERATOR == "mps" or plugin["profile"].startswith("py311-mps-"):
        model = _load_ultralytics_model(cache_key, plugin)
        has_person, confidence = _predict_person(model, raw, float(job["params"]["confidenceMin"]))
    else:
        # CPU profile remains the deterministic fixture detector used by offline contract tests.
        if model is None:
            _MODEL_CACHE[cache_key] = object()
        has_person = bool(raw and raw[0] & 1)
        confidence = 0.5 if has_person else 0.0
    output = {"hasPerson": has_person, "confidence": confidence,
              "imageAssetRef": asset_ref, "observedAt": observed.isoformat().replace("+00:00", "Z")}
    return {"protocol": PROTOCOL, "jobId": job["jobId"], "status": "SUCCEEDED", "output": output,
            "runtime": {"profile": PLUGIN_PROFILE, "accelerator": ACCELERATOR,
                        "model": os.path.basename(MODEL_PATH) if MODEL_PATH else "fixture", "durationMs": 0}}


def _load_ultralytics_model(cache_key, plugin):
    if MODEL_PATH is None or not os.path.isabs(MODEL_PATH):
        raise Rejected("MODEL_UNAVAILABLE")
    path = MODEL_PATH
    if os.path.islink(path) or not os.path.isfile(path):
        raise Rejected("MODEL_UNAVAILABLE")
    try:
        with open(path, "rb") as source:
            digest = hashlib.sha256(source.read()).hexdigest()
    except OSError:
        raise Rejected("MODEL_UNAVAILABLE")
    if digest != plugin["modelAsset"]["sha256"]:
        raise Rejected("MODEL_PIN_INVALID")
    if cache_key in _MODEL_CACHE:
        return _MODEL_CACHE[cache_key]
    try:
        from ultralytics import YOLO
        model = YOLO(path)
        model.to(ACCELERATOR)
    except Exception as error:
        raise Rejected("MODEL_UNAVAILABLE") from error
    _MODEL_CACHE[cache_key] = model
    return model


def _predict_person(model, raw, confidence_min):
    try:
        import numpy as np
        from PIL import Image
        image = np.asarray(Image.open(io.BytesIO(raw)).convert("RGB"))
        results = model.predict(source=image, device=ACCELERATOR, conf=confidence_min, verbose=False)
        boxes = getattr(results[0], "boxes", None) if results else None
        if boxes is None or len(boxes) == 0:
            return False, 0.0
        classes = boxes.cls.detach().cpu().tolist()
        confidences = boxes.conf.detach().cpu().tolist()
        person_confidences = [float(score) for cls, score in zip(classes, confidences) if int(cls) == 0]
        return bool(person_confidences), max(person_confidences, default=0.0)
    except Exception as error:
        raise Rejected("INFERENCE_FAILED") from error


def response(job_id, outcome):
    if isinstance(outcome, Rejected):
        outcome = {"protocol": PROTOCOL, "jobId": job_id, "status": "FAILED", "output": {"errorCode": str(outcome)}}
    return json.dumps(outcome, ensure_ascii=False, separators=(",", ":")).encode("utf-8")


def recv_exact(stream, count):
    data = bytearray()
    while len(data) < count:
        piece = stream.recv(count - len(data))
        if not piece:
            raise Rejected("PROTOCOL_INVALID")
        data.extend(piece)
    return bytes(data)


def serve(socket_path, expected=None):
    parent = os.path.dirname(socket_path)
    _require(os.path.isabs(socket_path) and os.path.isdir(parent), "WORKER_UNAVAILABLE")
    try:
        os.unlink(socket_path)
    except FileNotFoundError:
        pass
    listener = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
    listener.bind(socket_path)
    os.chmod(socket_path, stat.S_IRUSR | stat.S_IWUSR)
    listener.listen(8)
    try:
        while True:
            peer, _ = listener.accept()
            with peer:
                try:
                    size = struct.unpack(">I", recv_exact(peer, 4))[0]
                    _require(0 < size <= MAX_FRAME)
                    job = _json(recv_exact(peer, size))
                    job_id = job.get("jobId", "") if isinstance(job, dict) else ""
                    try:
                        result = execute(job, expected)
                    except Rejected as error:
                        result = error
                    payload = response(job_id, result)
                    _require(len(payload) <= MAX_FRAME)
                except Rejected as error:
                    payload = response("", error)
                peer.sendall(struct.pack(">I", len(payload)) + payload)
    finally:
        listener.close()
        try: os.unlink(socket_path)
        except FileNotFoundError: pass


def main():
    global PLUGIN_PROFILE, ACCELERATOR, MODEL_PATH
    parser = argparse.ArgumentParser()
    parser.add_argument("--socket", required=True)
    parser.add_argument("--expected-bundle-sha256")
    parser.add_argument("--expected-model-asset-id")
    parser.add_argument("--expected-model-asset-sha256")
    parser.add_argument("--profile", default=PLUGIN_PROFILE)
    parser.add_argument("--accelerator", choices=("cpu", "mps"), default=ACCELERATOR)
    parser.add_argument("--model-path", default="")
    args = parser.parse_args()
    PLUGIN_PROFILE = args.profile
    ACCELERATOR = args.accelerator
    MODEL_PATH = args.model_path or None
    if PLUGIN_PROFILE not in ("py311-cpu", "py311-mps-yolo-pose"):
        raise SystemExit("unsupported worker profile")
    if ACCELERATOR == "mps" and not PLUGIN_PROFILE.startswith("py311-mps-"):
        raise SystemExit("MPS worker requires an MPS profile")
    expected = None
    if args.expected_bundle_sha256 or args.expected_model_asset_id or args.expected_model_asset_sha256:
        if not (args.expected_bundle_sha256 and args.expected_model_asset_id and args.expected_model_asset_sha256):
            raise SystemExit("incomplete worker pin")
        expected = {"bundleSha256": args.expected_bundle_sha256,
                    "modelAsset": {"id": args.expected_model_asset_id, "sha256": args.expected_model_asset_sha256}}
    serve(args.socket, expected)


if __name__ == "__main__":
    main()
