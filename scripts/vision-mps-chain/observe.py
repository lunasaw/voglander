"""CPython profiler installed only in the private test venv.

Check the actual tensors and predictor on the production worker's successful
return. The Java UDS transport intentionally discards worker runtime metadata.
No imports, job fields, return values or model methods are replaced. The
one-shot marker in the fault test delays delivery after successful inference.
"""
import json
import os
import sys
import time


def observe(frame, event, result):
    if (event != "return" or frame.f_code.co_name != "execute"
            or frame.f_code.co_filename != os.environ["CHAIN_WORKER"]
            or not isinstance(result, dict) or result.get("status") != "SUCCEEDED"):
        return
    model = frame.f_locals.get("model")
    torch = sys.modules.get("torch")
    output = result["output"]
    evidence = {
        "pid": os.getpid(), "modelId": id(model), "runtime": result["runtime"],
        "asset": output["imageAssetRef"], "present": output["hasPerson"],
        "confidence": output["confidence"], "fallback": os.getenv("PYTORCH_ENABLE_MPS_FALLBACK"),
        "weights": next(model.model.parameters()).device.type if model and torch else None,
        "predictor": model.predictor.device.type if model and torch else None,
        "mpsBytes": torch.mps.current_allocated_memory() if torch else 0,
    }
    with open(os.path.join(os.environ["CHAIN_DIR"], "mps.jsonl"), "a", encoding="utf-8") as log:
        print(json.dumps(evidence), file=log)
    directory = os.environ["CHAIN_DIR"]
    try:
        os.rename(os.path.join(directory, "hold-next-reply"), os.path.join(directory, "reply-held"))
    except FileNotFoundError:
        return
    # Longer than the test job deadline. Production cancellation must reap this
    # process and close its connection before a replacement can take another job.
    time.sleep(60)


if sys.argv[0] == os.getenv("CHAIN_WORKER"):
    sys.setprofile(observe)
