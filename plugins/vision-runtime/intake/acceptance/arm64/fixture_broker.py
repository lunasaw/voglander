import hashlib, os, pathlib, socket, stat, time
from cryptography.hazmat.primitives.asymmetric.ed25519 import Ed25519PrivateKey
from cryptography.hazmat.primitives.serialization import Encoding, PublicFormat
from broker_wire import MAX_FRAME, Rejected
from uds_broker import process_client

exchange=pathlib.Path("/exchange")
wire=pathlib.Path("/wire")
assert os.getuid()==65534
assert len(pathlib.Path("/proc/net/route").read_text().splitlines())==1
assert not pathlib.Path("/var/run/docker.sock").exists()
assert stat.S_IMODE(wire.stat().st_mode)==0o700
assert stat.S_IMODE(exchange.stat().st_mode)==0o700

def exchange_worker(staged):
    # Test-only Docker adapter: no Podman/docker command, daemon socket, URL or host path.
    request=exchange/"request.next"
    answer=exchange/"response"
    with request.open("xb") as sink:
        while chunk:=staged.read(65536):
            sink.write(chunk)
    request.rename(exchange/"request")
    deadline=time.monotonic()+8
    while not answer.exists():
        if time.monotonic()>=deadline: raise Rejected("VALIDATOR_UNAVAILABLE")
        time.sleep(.01)
    with answer.open("rb") as source:
        result=source.read(MAX_FRAME+1)
    answer.unlink()
    if len(result)>MAX_FRAME: raise Rejected("VALIDATOR_UNAVAILABLE")
    return result

# Fixture key is in process memory only; no file or key is put on the validator volume.
signer=Ed25519PrivateKey.generate()
wire.joinpath("signer.pub").write_bytes(signer.public_key().public_bytes(Encoding.DER,PublicFormat.SubjectPublicKeyInfo))
sock=wire/"intake.sock"
try:
    with socket.socket(socket.AF_UNIX,socket.SOCK_STREAM) as server:
        server.bind(str(sock)); sock.chmod(0o600); server.listen(1); server.settimeout(15)
        wire.joinpath("ready").write_bytes(b"yes")
        for _ in range(2):
            peer,_=server.accept()
            with peer:
                process_client(peer,wire,"site-a",os.environ["VALIDATOR_FIXTURE_DIGEST"],exchange_worker,signer)
    print("BROKER actual Python process, two UDS connections, Ed25519 key memory only.")
finally:
    sock.unlink(missing_ok=True)
