"""Inside the trusted read-only validator image; only statically parses ZIP data."""
import json
import pathlib
import sys
import tempfile
from broker_wire import MAX_FRAME, Rejected, copy_zip, read_header
from receipt_projection import IntakeContractError, project_receipt

def validate(source, temp_root=None):
    from artifact_validation import BundleError, validate_bundle
    header=read_header(source)
    try:
        with tempfile.TemporaryDirectory(dir=temp_root) as tmp:
            path=pathlib.Path(tmp,"bundle.zip")
            with open(path,"w+b") as artifact:
                copy_zip(source,artifact,header)
            result=validate_bundle(path)
            receipt=project_receipt(result,site=header["site"],ticket=header["ticket"],expected_zip_sha256=header["zipSha256"],
                                    validator_sha256="0"*64,valid_until_epoch_ms=1)
            return {key:receipt[key] for key in ("zipSha256","manifestSha256","pluginId","version","profiles")}
    except BundleError as exc:
        raise Rejected("ZIP_STATIC_REJECTED") from exc
    except IntakeContractError as exc:
        raise Rejected("BUNDLE_OUTSIDE_CONTRACT") from exc

def main():
    try:
        metadata=validate(sys.stdin.buffer)
    except Rejected as error:
        metadata={"errorCode":error.code}
    except (OSError,RuntimeError,ValueError):
        metadata={"errorCode":"VALIDATOR_UNAVAILABLE"}
    out=json.dumps(metadata,separators=(",",":"),ensure_ascii=True).encode("ascii")
    if len(out)>MAX_FRAME: raise SystemExit(2)
    sys.stdout.buffer.write(out)
    sys.stdout.buffer.flush()

if __name__=="__main__":
    main()
