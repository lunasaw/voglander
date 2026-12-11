"""Shared framing for the private Intake v1 transport (no signer or execution here)."""
import hashlib
import json
import re
import struct

PROTOCOL = "voglander.vision.intake.transport.v1"
MAX_FRAME = 16 * 1024
MAX_ZIP = 64 * 1024 * 1024
CHUNK = 64 * 1024
_SITE = re.compile(r"[a-z0-9_-]{1,96}\Z")
_TICKET = re.compile(r"[a-f0-9]{32}\Z")
_SHA = re.compile(r"[a-f0-9]{64}\Z")
_HEADER = {"protocol","site","ticket","zipSha256","compressedBytes"}

class Rejected(Exception):
    codes = {"REQUEST_INVALID","BUNDLE_DIGEST_MISMATCH","BUNDLE_OUTSIDE_CONTRACT","ZIP_STATIC_REJECTED","VALIDATOR_UNAVAILABLE"}
    def __init__(self, code):
        if code not in self.codes:
            raise ValueError("unknown error code")
        self.code=code
        super().__init__(code)

def json_decode(data):
    def unique(pairs):
        result={}
        for k,v in pairs:
            if k in result:
                raise ValueError("repeated JSON member")
            result[k]=v
        return result
    return json.loads(data,object_pairs_hook=unique,parse_constant=lambda _v: (_ for _ in ()).throw(ValueError("invalid number")))

def read_exact(source,size):
    out=bytearray()
    while len(out)<size:
        part=source.read(size-len(out))
        if not part: raise Rejected("REQUEST_INVALID")
        out.extend(part)
    return bytes(out)

def read_header(source):
    limit=struct.unpack(">I",read_exact(source,4))[0]
    if not 1<=limit<=MAX_FRAME:
        raise Rejected("REQUEST_INVALID")
    try:
        header=json_decode(read_exact(source,limit))
        if not isinstance(header,dict) or set(header)!=_HEADER or header["protocol"]!=PROTOCOL:
            raise ValueError()
        if not (_SITE.fullmatch(header["site"]) and _TICKET.fullmatch(header["ticket"]) and _SHA.fullmatch(header["zipSha256"])):
            raise ValueError()
        length=header["compressedBytes"]
        if type(length) is not int or not 1<=length<=MAX_ZIP:
            raise ValueError()
        return header
    except (ValueError,TypeError,UnicodeError,RecursionError) as exc:
        raise Rejected("REQUEST_INVALID") from exc

def stage_frame(source,stream,header):
    """Retain the original bytes but reconstruct the small envelope under platform control."""
    data=json.dumps(header,separators=(",",":"),ensure_ascii=True).encode("ascii")
    stream.write(struct.pack(">I",len(data)))
    stream.write(data)
    return copy_zip(source,stream,header)

def copy_zip(source,dest,header):
    remaining=header["compressedBytes"]
    sha=hashlib.sha256()
    while remaining:
        part=source.read(min(CHUNK,remaining))
        if not part: raise Rejected("REQUEST_INVALID")
        remaining-=len(part)
        dest.write(part)
        sha.update(part)
    if source.read(1): raise Rejected("REQUEST_INVALID")
    if sha.hexdigest()!=header["zipSha256"]: raise Rejected("BUNDLE_DIGEST_MISMATCH")
    dest.flush()
    dest.seek(0)
    return sha.hexdigest()

def write_frame(sink,obj):
    data=json.dumps(obj,separators=(",",":"),ensure_ascii=True).encode("ascii")
    if len(data)>MAX_FRAME: raise Rejected("VALIDATOR_UNAVAILABLE")
    sink.write(struct.pack(">I",len(data)))
    sink.write(data)
    sink.flush()
