import json, os, pathlib, stat, time
from broker_wire import MAX_FRAME, Rejected
from validator_child import validate

exchange=pathlib.Path("/exchange")
assert os.getuid()==65534
assert stat.S_IMODE(exchange.stat().st_mode)==0o700
assert len(pathlib.Path("/proc/net/route").read_text().splitlines())==1
assert not pathlib.Path("/wire").exists()
assert not pathlib.Path("/var/run/docker.sock").exists()

for _ in range(2):
    request=exchange/"request"
    deadline=time.monotonic()+18
    while not request.exists():
        if time.monotonic()>=deadline: raise RuntimeError("fixture request timeout")
        time.sleep(.01)
    try:
        with request.open("rb") as incoming:
            result=validate(incoming)
    except Rejected as error:
        result={"errorCode":error.code}
    request.unlink()
    response=exchange/"response.next"
    encoded=json.dumps(result,separators=(",",":"),ensure_ascii=True).encode("ascii")
    assert len(encoded)<=MAX_FRAME
    response.write_bytes(encoded)
    response.rename(exchange/"response")
    print("VALIDATOR static-only result:", "ZIP_STATIC_REJECTED" if "errorCode" in result else "ZIP_STATIC_PASS")
