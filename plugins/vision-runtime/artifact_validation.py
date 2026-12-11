"""Offline static validation only. No extraction, dependency installation or code execution."""
from dataclasses import dataclass
from hashlib import sha256
import json
import math
import os
from pathlib import Path
import re
import stat
import struct
import zlib
from zipfile import BadZipFile, ZipFile, ZIP_DEFLATED, ZIP_STORED

from jsonschema import Draft202012Validator, FormatChecker
from jsonschema.exceptions import SchemaError
import yaml


class BundleError(ValueError):
    """The submitted input is unsupported or fails validation."""


@dataclass(frozen=True)
class Limits:
    max_zip: int = 512 * 1024**2
    max_total: int = 1024 * 1024**2
    max_file: int = 256 * 1024**2
    max_entries: int = 8192
    max_metadata: int = 1024**2
    max_ratio: int = 200


@dataclass(frozen=True)
class VerifiedBundle:
    """Verified declarations, never authorization to execute; preserve exact bundle digest."""
    manifest: dict
    sha256: str
    files: dict
    profile_artifacts: dict


class _StrictYaml(yaml.SafeLoader):
    def compose_node(self, parent, index):
        if self.check_event(yaml.AliasEvent) or getattr(self.peek_event(), "anchor", None):
            raise BundleError("YAML anchors and aliases are not supported")
        return super().compose_node(parent, index)

    def construct_mapping(self, node, deep=False):
        keys = set()
        for key_node, _ in node.value:
            key = self.construct_object(key_node, deep=deep)
            if not isinstance(key, str) or key in keys:
                raise BundleError("YAML mapping keys must be unique strings")
            keys.add(key)
        return super().construct_mapping(node, deep=deep)


_PATH = re.compile(r"[A-Za-z0-9_.+-]+(?:/[A-Za-z0-9_.+-]+)*\Z")
_HASH = re.compile(r"[0-9a-f]{64}\Z")
_PACKAGE = re.compile(r"[A-Za-z0-9_.-]+(?:=[A-Za-z0-9_.+*=-]+)?\Z")
_PIP = re.compile(r"[A-Za-z0-9_.-]+==[A-Za-z0-9_.+-]+(?:\s+--hash=sha256:[a-f0-9]{64})+\Z")
_URL = re.compile(r"(?:[A-Za-z][A-Za-z0-9+.-]*://|(?:^|[\s=(])(?:file|https?|ftp|git|rtsp):|^[\/\\])", re.I)
_DOS_NAMES = {"aux", "con", "nul", "prn", *(f"com{i}" for i in range(1, 10)), *(f"lpt{i}" for i in range(1, 10))}
_SCHEMA_DIR = Path(__file__).parent / "schemas"
_BUILD_SEGMENTS = {"activate.d", "deactivate.d", "conda-meta", ".github", ".git"}
_BUILD_NAMES = re.compile(
    r"(?:dockerfile|containerfile|makefile|setup\.py|setup\.cfg|pyproject\.toml|"
    r"(?:pre-link|post-link|pre-unlink|install|uninstall|activate|deactivate)\.(?:py|sh|bash|zsh|cmd|bat|ps1))(?:\..*)?\Z"
)
_ASSET_SUFFIXES = (".onnx", ".onnx.data", ".safetensors", ".tflite", ".json", ".csv", ".labels", ".png", ".jpg", ".jpeg")
_SAMPLE_SUFFIXES = (".mp4", ".mkv", ".webm", ".png", ".jpg", ".jpeg")



def _require(condition, message):
    if not condition:
        raise BundleError(message)


def _path(value):
    _require(isinstance(value, str) and len(value) <= 240 and _PATH.fullmatch(value), "unsafe artifact path")
    _require(all(len(p) <= 100 and p not in {".", ".."} and not p.endswith(".")
                 and p.split(".")[0].lower() not in _DOS_NAMES for p in value.split("/")), "unsafe artifact segment")
    return value


def _no_network(value, depth=0):
    _require(depth < 32, "document nesting limit exceeded")
    if isinstance(value, dict):
        for k,v in value.items():
            _require(isinstance(k, str) and not _URL.search(k), "invalid document key")
            _no_network(v, depth+1)
    elif isinstance(value, list):
        for v in value:
            _no_network(v, depth+1)
    elif isinstance(value, str):
        _require(not _URL.search(value), "external sources are not supported")
    else:
        _require(value is None or isinstance(value,(bool,int)) or isinstance(value,float) and math.isfinite(value),
                 "unsupported JSON value")


def _unique_pairs(pairs):
    answer = {}
    for k, v in pairs:
        _require(k not in answer, "duplicate JSON key")
        answer[k] = v
    return answer


def _json(data):
    return json.loads(data, object_pairs_hook=_unique_pairs)


def _schema(name, value):
    schema = _json((_SCHEMA_DIR / f"{name}.schema.json").read_bytes())
    error = next(Draft202012Validator(schema, format_checker=FormatChecker()).iter_errors(value), None)
    _require(error is None, f"invalid {name} schema")


def validate_job(value):
    _schema("job", value)
    _no_network(value["params"])


def validate_event(value, *, execution_id, detector):
    _schema("event", value)
    _require(value["source"] == f"urn:voglander:execution:{execution_id}" and value["data"]["detectionType"] == detector,
             "event does not match the authenticated execution")
    _no_network(value["data"])
    for obj in value["data"].get("objects", []):
        if "bbox" in obj:
            x, y, width, height = obj["bbox"]
            _require(x + width <= 1.000000000001 and y + height <= 1.000000000001, "bbox outside normalized image")


def _local_header(stream, info):
    pos = stream.tell()
    try:
        stream.seek(info.header_offset)
        header = stream.read(30)
        _require(len(header) == 30 and header[:4] == b"PK\x03\x04", "invalid local ZIP header")
        flags, method = struct.unpack_from("<HH", header, 6)
        size, extra = struct.unpack_from("<HH", header, 26)
        _require(flags == info.flag_bits and method == info.compress_type and not extra
                 and stream.read(size) == info.orig_filename.encode("ascii"), "mismatched local ZIP member")
    finally:
        stream.seek(pos)


def _entries(z, stream, limits):
    infos = z.infolist()
    _require(0 < len(infos) <= limits.max_entries, "ZIP entry count outside limits")
    tree = {}
    files = {}
    explicit = set()
    total = 0
    for entry in infos:
        d = entry.is_dir()
        name = _path(entry.orig_filename[:-1] if d else entry.orig_filename)
        parts = name.lower().split("/")
        _require(not _BUILD_SEGMENTS.intersection(parts) and not any(_BUILD_NAMES.fullmatch(v) for v in parts),
                 "installer or activation content is forbidden")
        _require(name.casefold() not in explicit, "duplicate or case-folded ZIP member")
        explicit.add(name.casefold())
        pieces = name.split("/")
        for i in range(1, len(pieces)+1):
            key = "/".join(pieces[:i])
            node = (key, i < len(pieces) or d)
            _require(tree.setdefault(key.casefold(), node) == node, "case-folded or file/directory collision")
        mode = entry.external_attr >> 16
        _require(entry.create_system in (0,3) and stat.S_IFMT(mode) in (0,stat.S_IFDIR if d else stat.S_IFREG)
                 and not mode & 0o7000 and not entry.external_attr & 0x40 and not entry.extra,
                 "unsupported file type or ZIP metadata (links and extras forbidden)")
        _require(entry.compress_type in (ZIP_STORED,ZIP_DEFLATED) and not entry.flag_bits & ~0x080E, "unsupported ZIP flags or encoding")
        _local_header(stream, entry)
        _require(d is False or entry.file_size == 0, "invalid directory data")
        total += entry.file_size
        _require(total <= limits.max_total and 0 <= entry.file_size <= limits.max_file
                 and entry.file_size <= limits.max_ratio * max(1,entry.compress_size), "ZIP expansion limit exceeded")
        if not d:
            files[name] = entry
    return files


def _validate(z, stream, limits, allowed_base_profiles):
    files = _entries(z,stream,limits)
    def read(p):
        _require(_path(p) in files and files[p].file_size <= limits.max_metadata, "missing or oversized metadata file")
        return z.read(files[p])
    hashes = {}
    for line in read("checksums.sha256").decode("utf8").splitlines():
        digest, sep, p = line.partition("  ")
        _require(sep and _HASH.fullmatch(digest) and _path(p) not in hashes, "invalid checksum list")
        hashes[p] = digest
    _require(set(hashes) == set(files)-{"checksums.sha256"}, "checksum list and ZIP members differ")
    for p, expected in hashes.items():
        digest = sha256()
        count = 0
        with z.open(files[p]) as handle:
            while chunk := handle.read(65536):
                count += len(chunk)
                _require(count <= files[p].file_size, "invalid decompressed file size")
                digest.update(chunk)
        _require(count == files[p].file_size and digest.hexdigest() == expected, "ZIP member digest mismatch")
    m = yaml.load(read("plugin.yaml"), Loader=_StrictYaml)
    _schema("manifest",m)
    _no_network(m)
    used = {"plugin.yaml"}
    def need(p):
        _require(_path(p) in hashes, "missing declared artifact")
        used.add(p)
        return p
    def role(p, roots, suffixes):
        _require(_path(p).startswith(roots) and p.endswith(suffixes), "artifact path does not match its role")
        return p
    def module(entry):
        need(entry.replace(".","/")+".py")
    module(m["entrypoint"])
    test = m["selfTest"]
    module(test["entrypoint"])
    for k in ("positive","negative"):
        need(role(test[k], ("samples/",), _SAMPLE_SUFFIXES))
    need(role(test["expected"], ("samples/",), (".json",)))
    _require(test["positive"] != test["negative"] and hashes[test["positive"]] != hashes[test["negative"]],
             "positive and negative samples must differ")
    _require(isinstance(_json(read(test["expected"])), dict), "expected self-test report must be an object")
    def digests(items):
        answer = {}
        _require(isinstance(items,list), "artifact index must be a list")
        for item in items:
            _require(isinstance(item,dict) and set(item)=={"path","sha256"}, "invalid local artifact declaration")
            p = need(item["path"])
            _require(p not in answer and item["sha256"]==hashes[p], "duplicate artifact or digest mismatch")
            answer[p] = hashes[p]
        return answer
    for asset in m["assets"]:
        role(asset["path"], ("models/", "assets/"), _ASSET_SUFFIXES)
    digests(m["assets"])
    detectors = set()
    for det in m["detectors"]:
        _require(det["id"] not in detectors,"duplicate detector")
        detectors.add(det["id"])
        schema = _json(read(need(role(det["paramsSchema"], ("schemas/",), (".json",)))))
        _require(isinstance(schema,dict) and schema.get("type")=="object","parameter schema must describe an object")
        dialect = schema.pop("$schema",None)
        _require(dialect in (None,"https://json-schema.org/draft/2020-12/schema"), "unknown parameters schema dialect")
        _no_network(schema)
        def local_schema(x):
            if isinstance(x,dict):
                for k,v in x.items():
                    _require(k not in ("$ref","$dynamicRef","$recursiveRef","$id","$schema"),"external and nested schema references not allowed")
                    local_schema(v)
            elif isinstance(x,list):
                for a in x: local_schema(a)
        local_schema(schema)
        Draft202012Validator.check_schema(schema)
    profiles = {}
    claimed = set()
    for p in m["runtimes"]:
        _require(p["id"] not in profiles and p["baseProfile"] in allowed_base_profiles, "duplicate runtime or unsupported base")
        _require(({"linux-64":"linux/amd64","linux-aarch64":"linux/arm64"}[p["condaSubdir"]]) == p["platform"],
                 "Conda/OCI platform mismatch")
        keys = ["environment","condaLock","pipLock","explicitLocal","artifactIndex","condaPackages","wheelhouse"]
        pn = [_path(p[k]) for k in keys]
        _require(len(set(pn)) == len(pn) and claimed.isdisjoint(pn), "runtime artifacts must not be shared")
        claimed.update(pn)
        _require(p["environment"].endswith(("/environment.yml","/conda.yaml")), "runtime needs its own environment manifest")
        env = yaml.load(read(need(p["environment"])),Loader=_StrictYaml)
        _require(isinstance(env,dict) and set(env)<={"name","dependencies","channels"} and env.get("channels",[]) in ([],["nodefaults"])
                 and isinstance(env.get("dependencies"),list) and env["dependencies"]
                 and all(isinstance(x,str) and _PACKAGE.fullmatch(x) for x in env["dependencies"]), "unsupported Conda environment intent")
        lock = yaml.load(read(need(p["condaLock"])),Loader=_StrictYaml)
        _require(isinstance(lock,dict) and set(lock)=={"version","packages"}
                 and type(lock["version"]) is int and lock["version"] == 1, "invalid offline Conda lock projection")
        index = digests(_json(read(need(p["artifactIndex"]))))
        def under(path, root):
            return path.rpartition("/")[0] == root
        packages = {f for f in index if under(f,p["condaPackages"]) and f.endswith((".conda",".tar.bz2"))}
        wheels = {f for f in index if under(f,p["wheelhouse"]) and f.endswith(".whl")}
        _require(packages and (packages | wheels)==set(index)
                 and set(index)=={f for f in files if f.startswith((p["condaPackages"]+"/",p["wheelhouse"]+"/"))},
                 "profile files and local package index differ")
        _require(digests(lock["packages"]) == {name:index[name] for name in packages},
                 "offline Conda lock and local package index differ")
        _require(claimed.isdisjoint(index), "duplicate profile artifact")
        claimed.update(index)
        explicit = read(need(p["explicitLocal"])).decode("utf8").splitlines()
        _require(explicit and explicit[0]=="@EXPLICIT" and len(explicit)==len(packages)+1
                 and set(explicit[1:])==packages, "explicit lock must list exactly the local Conda packages")
        pip = read(need(p["pipLock"])).decode("utf8").splitlines()
        locked= set()
        for line in pip:
            if not line: continue
            _require(bool(_PIP.fullmatch(line)), "pip lock must be fully pinned and hash-only")
            locked.update(re.findall(r"--hash=sha256:([0-9a-f]{64})",line))
        _require(locked == {index[f] for f in wheels}, "pip lock and wheelhouse hashes differ")
        profiles[p["id"]] = index
    _require(all(p in used or (p.startswith("app/") and p.endswith(".py")) for p in hashes),
             "unrecognized or undeclared package member")
    return m, hashes, profiles


def validate_bundle(path, *, limits=Limits(), allowed_base_profiles=frozenset({"py311-cpu","py311-cuda"})):
    """Accept a platform-owned immutable ZIP path; never use this as a safe-extraction API."""
    try:
        with Path(path).open("rb") as stream:
            _require(stat.S_ISREG(os.fstat(stream.fileno()).st_mode), "bundle is not a regular file")
            size = stream.seek(0,2)
            _require(0 < size <= limits.max_zip, "ZIP compressed size outside limits")
            stream.seek(0)
            digest = sha256()
            while chunk := stream.read(65536):
                digest.update(chunk)
            stream.seek(0)
            with ZipFile(stream) as z:
                m, hashes, profiles = _validate(z,stream,limits,allowed_base_profiles)
            return VerifiedBundle(m,digest.hexdigest(),hashes,profiles)
    except BundleError:
        raise
    except (OSError,ValueError,BadZipFile,RuntimeError,SchemaError,yaml.YAMLError,zlib.error,RecursionError) as exc:
        raise BundleError("invalid ZIP or artifact metadata") from exc
