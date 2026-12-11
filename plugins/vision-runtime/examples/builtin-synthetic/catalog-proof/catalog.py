"""Read-only platform preload proof. Not an upload service, installer or registry."""
import fcntl
from dataclasses import dataclass
from hashlib import sha256
import hmac
import json
import os
import stat

from cryptography.exceptions import InvalidSignature
from cryptography.hazmat.primitives.asymmetric.ed25519 import Ed25519PublicKey
from artifact_validation import BundleError, Limits, validate_bundle

CATALOG_CAP = 16 * 1024
BUNDLE_CAP = 96 * 1024**2
TOTAL_CAP = 192 * 1024**2
IDENTITIES = (("voglander.synthetic-face", "virtual-face"),
              ("voglander.synthetic-person", "virtual-person"))
PROFILE = "cpu-linux-arm64-fixture"
COLUMNS = {"id", "detector", "version", "zipSha256", "bytes", "manifestSha256",
           "modelSha256", "sbomSha256", "profile", "platform"}
FLAGS = os.O_RDONLY | os.O_CLOEXEC | os.O_NOFOLLOW | os.O_NONBLOCK


@dataclass(frozen=True)
class Policy:
    """Constructed only by trusted deployment code, never from a catalog or request."""
    enabled: bool = False
    public_key: bytes = b""
    catalog_sha: str = ""
    catalog_epoch: int = 0


def _require(result):
    if not result:
        raise ValueError("preload evidence rejected")


def _digest(s):
    return type(s) is str and len(s) == 64 and all(c in "0123456789abcdef" for c in s)


def _pairs(pairs):
    obj = {}
    for k, v in pairs:
        _require(k not in obj)
        obj[k] = v
    return obj


def _read(fd, name, max_bytes):
    with os.fdopen(os.open(name, FLAGS, dir_fd=fd), "rb") as f:
        info = os.fstat(f.fileno())
        _require(stat.S_ISREG(info.st_mode) and 0 < info.st_size <= max_bytes and info.st_mode & 0o022 == 0)
        data = f.read(max_bytes + 1)
        _require(len(data) == info.st_size)
        return data


def _catalog(fd, policy):
    raw = _read(fd, "catalog.json", CATALOG_CAP)
    signature = _read(fd, "catalog.ed25519", 64)
    _require(_digest(policy.catalog_sha) and hmac.compare_digest(sha256(raw).hexdigest(), policy.catalog_sha))
    Ed25519PublicKey.from_public_bytes(policy.public_key).verify(signature, raw)
    index = json.loads(raw.decode("utf-8"), object_pairs_hook=_pairs)
    _require(set(index) == {"schema", "purpose", "epoch", "entries"} and index["schema"] == 1
             and index["purpose"] == "voglander-synthetic-preload-only"
             and type(index["epoch"]) is int and index["epoch"] == policy.catalog_epoch)
    rows = index["entries"]
    _require(type(rows) is list and len(rows) == len(IDENTITIES))
    for item, (plugin, detector) in zip(rows, IDENTITIES):
        _require(type(item) is dict and set(item) == COLUMNS and item["id"] == plugin and item["detector"] == detector
                 and item["version"] == "0.1.0" and item["profile"] == PROFILE and item["platform"] == "linux/arm64"
                 and type(item["bytes"]) is int and 0 < item["bytes"] <= BUNDLE_CAP)
        _require(all(_digest(item[k]) for k in ("zipSha256","manifestSha256","modelSha256","sbomSha256")))
    _require(sum(x["bytes"] for x in rows) <= TOTAL_CAP and len({x["zipSha256"] for x in rows}) == len(rows))
    return rows


def _verified_archive(root, item):
    name = item["zipSha256"] + ".zip"  # No location comes from a tenant or catalog field.
    with os.fdopen(os.open(name, FLAGS, dir_fd=root), "rb") as incoming:
        info = os.fstat(incoming.fileno())
        _require(stat.S_ISREG(info.st_mode) and info.st_mode & 0o022 == 0 and info.st_size == item["bytes"])
        # #151 re-opens a path. Pass it only a process-generated immutable sealed snapshot.
        sealed = os.memfd_create("trusted-vision-preload-proof", os.MFD_CLOEXEC | os.MFD_ALLOW_SEALING)
        try:
            remaining = item["bytes"]
            digest = sha256()
            with os.fdopen(os.dup(sealed), "wb") as stage:
                while remaining:
                    chunk = incoming.read(min(1024**2,remaining))
                    _require(chunk)
                    digest.update(chunk)
                    stage.write(chunk)
                    remaining -= len(chunk)
                _require(not incoming.read(1))
            _require(hmac.compare_digest(digest.hexdigest(),item["zipSha256"]))
            seals = fcntl.F_SEAL_WRITE | fcntl.F_SEAL_GROW | fcntl.F_SEAL_SHRINK | fcntl.F_SEAL_SEAL
            fcntl.fcntl(sealed, fcntl.F_ADD_SEALS, seals)
            _require(fcntl.fcntl(sealed, fcntl.F_GET_SEALS) == seals)
            result = validate_bundle(f"/proc/self/fd/{sealed}", limits=Limits(max_zip=BUNDLE_CAP))
        finally:
            os.close(sealed)
    m = result.manifest
    _require(result.sha256 == item["zipSha256"] and result.files["plugin.yaml"] == item["manifestSha256"]
             and result.files["models/detector.onnx"] == item["modelSha256"] and m["id"] == item["id"]
             and m["version"] == item["version"] and len(m["detectors"]) == len(m["runtimes"]) == 1
             and m["detectors"][0]["id"] == item["detector"] and m["runtimes"][0]["id"] == item["profile"]
             and m["runtimes"][0]["platform"] == item["platform"])
    return len(result.profile_artifacts[item["profile"]])


def inspect(root_fd=None, policy=Policy()):
    """An inventory probe, with no side effects beyond transient sealed memory."""
    if not policy.enabled:
        return {"status":"ABSENT","reason":"DISABLED"}
    if root_fd is None:
        return {"status":"ABSENT","reason":"NOT_PROVISIONED"}
    try:
        # Caller pins an already-opened, dedicated, read-only directory descriptor.
        mode = os.fstat(root_fd).st_mode
        _require(stat.S_ISDIR(mode) and mode & 0o022 == 0 and os.fstatvfs(root_fd).f_flag & os.ST_RDONLY)
        items = _catalog(root_fd, policy)
    except FileNotFoundError:
        # A partial signed index must not look the same as disabled or absent mount.
        return {"status":"REJECTED","reason":"INDEX_INCOMPLETE"}
    except (ValueError,TypeError,KeyError,AttributeError,InvalidSignature,OSError):
        return {"status":"REJECTED","reason":"INDEX_UNTRUSTED"}
    results = []
    for item in items:
        info = {"id":item["id"],"version":item["version"]}
        try:
            # Bind the approval's companion inventory bytes without treating it as legal clearance.
            sbom = _read(root_fd,item["sbomSha256"]+".json",1024**2)
            _require(hmac.compare_digest(sha256(sbom).hexdigest(),item["sbomSha256"]))
            info.update(status="AVAILABLE",artifactCount=_verified_archive(root_fd,item))
        except FileNotFoundError:
            info.update(status="ABSENT",reason="ARTIFACT_NOT_PROVISIONED")
        except (ValueError,TypeError,KeyError,BundleError,OSError):
            info.update(status="REJECTED",reason="ARTIFACT_UNTRUSTED")
        results.append(info)
    state = ("REJECTED" if any(x["status"]=="REJECTED" for x in results) else
             "AVAILABLE" if all(x["status"]=="AVAILABLE" for x in results) else "ABSENT")
    return {"status":state,"entries":results,"publication":"NOT_EVALUATED"}
