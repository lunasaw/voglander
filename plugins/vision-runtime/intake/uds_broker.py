"""Private Intake v1 broker. The Ed25519 signer is a separate host process, never a container input."""
import argparse
import base64
import json
import os
import pathlib
import selectors
import socket
import stat
import subprocess
import tempfile
import time
from broker_wire import MAX_FRAME, Rejected, json_decode, read_header, stage_frame, write_frame
from receipt_projection import IntakeContractError, project_receipt, signing_bytes

PODMAN = "/usr/bin/podman"
WORKER = "/opt/vision/intake/validator_child.py"
PYTHON = "/usr/local/bin/python3"
RESULT_KEYS = {"zipSha256","manifestSha256","pluginId","version","profiles"}

def independent_environment():
    # Preserve only operator-owned HOME/runtime dir for rootless Podman; no private key or service credentials.
    return {k:os.environ[k] for k in ("PATH","HOME","XDG_RUNTIME_DIR","USER","LOGNAME") if k in os.environ} | {"PATH":"/usr/bin:/bin"}

def already_private(directory):
    st=directory.lstat()
    return stat.S_ISDIR(st.st_mode) and st.st_uid==os.getuid() and stat.S_IMODE(st.st_mode)==0o700

def command_output(command,limit=MAX_FRAME,timeout=4):
    return bounded_child(command,None,limit,timeout)

def bounded_child(command, source, limit, timeout):
    expires=time.monotonic()+timeout
    with subprocess.Popen(command,stdin=source if source is not None else subprocess.DEVNULL,stdout=subprocess.PIPE,
                          stderr=subprocess.DEVNULL,close_fds=True,env=independent_environment()) as child:
        try:
            acquired=bytearray()
            with selectors.DefaultSelector() as selector:
                selector.register(child.stdout,selectors.EVENT_READ)
                while True:
                    remaining=expires-time.monotonic()
                    if remaining<=0 or not selector.select(remaining): raise Rejected("VALIDATOR_UNAVAILABLE")
                    part=os.read(child.stdout.fileno(),min(limit+1-len(acquired),4096))
                    if not part: break
                    acquired.extend(part)
                    if len(acquired)>limit: raise Rejected("VALIDATOR_UNAVAILABLE")
            if child.wait(timeout=max(.01,expires-time.monotonic()))!=0:
                raise Rejected("VALIDATOR_UNAVAILABLE")
            return bytes(acquired)
        except (subprocess.TimeoutExpired, Rejected):
            child.kill()
            child.wait()
            raise Rejected("VALIDATOR_UNAVAILABLE")

class RootlessPodman:
    def __init__(self,image,validator_digest):
        if os.geteuid()==0 or not image.startswith("localhost/voglander-static-validator@sha256:") or image.rsplit(":",1)[1]!=validator_digest:
            raise Rejected("VALIDATOR_UNAVAILABLE")
        if len(validator_digest)!=64 or any(c not in "0123456789abcdef" for c in validator_digest):
            raise Rejected("VALIDATOR_UNAVAILABLE")
        self.image=image
        info=self.parse(command_output([PODMAN,"info","--format","json"],limit=256*1024))
        if info.get("host",{}).get("security",{}).get("rootless") is not True:
            raise Rejected("VALIDATOR_UNAVAILABLE")
        if self.parse(command_output([PODMAN,"image","inspect",image],limit=256*1024),array=True)[0].get("Digest") != "sha256:"+validator_digest:
            raise Rejected("VALIDATOR_UNAVAILABLE")

    @staticmethod
    def parse(raw,array=False):
        value=json_decode(raw)
        if array:
            if not isinstance(value,list) or len(value)!=1 or not isinstance(value[0],dict):
                raise Rejected("VALIDATOR_UNAVAILABLE")
        elif not isinstance(value,dict):
            raise Rejected("VALIDATOR_UNAVAILABLE")
        return value

    @staticmethod
    def command(image):
        return [PODMAN,"create","--pull=never","--network=none","--read-only","--read-only-tmpfs=false",
                "--tmpfs=/tmp:rw,noexec,nosuid,nodev,size=96m,mode=1777","--image-volume=ignore",
                "--cap-drop=ALL","--security-opt=no-new-privileges","--http-proxy=false","--no-hosts",
                "--user=65534:65534","--pids-limit=24","--memory=384m","--cpus=1","--timeout=8","--interactive",
                "--entrypoint="+PYTHON,image,"-I","-B","-c",
                 'import sys,runpy;sys.path[:0]=["/opt/vision/intake","/opt/vision"];runpy.run_path("/opt/vision/intake/validator_child.py",run_name="__main__")']

    @staticmethod
    def verify_created(container):
        host=container.get("HostConfig",{})
        config=container.get("Config",{})
        mounts=container.get("Mounts",[])
        # Refuse broker host mounts even if operator/container configuration was changed outside this program.
        if (host.get("NetworkMode")!="none" or host.get("Privileged") is not False or host.get("ReadonlyRootfs") is not True
            or host.get("Binds") or host.get("CapAdd") or config.get("User")!="65534:65534"
            or any(mount.get("Type")!="tmpfs" or mount.get("Destination")!="/tmp" for mount in mounts)):
            raise Rejected("VALIDATOR_UNAVAILABLE")

    def __call__(self,source):
        container=command_output(self.command(self.image),limit=128,timeout=3).decode("ascii").strip()
        if len(container)!=64 or any(c not in "0123456789abcdef" for c in container):
            raise Rejected("VALIDATOR_UNAVAILABLE")
        try:
            settings=self.parse(command_output([PODMAN,"container","inspect",container],limit=256*1024,timeout=2),array=True)[0]
            self.verify_created(settings)
            return bounded_child([PODMAN,"start","--attach","--interactive",container],source,MAX_FRAME,8)
        finally:
            try:
                command_output([PODMAN,"rm","-f",container],limit=256,timeout=3)
            except (OSError,Rejected):
                # No positive receipt when the resource lifecycle has not closed.
                raise Rejected("VALIDATOR_UNAVAILABLE")

def private_key(location):
    # Open host-only Ed25519 key, never expose it as a subprocess fd, mount, env or argument.
    from cryptography.hazmat.primitives.asymmetric.ed25519 import Ed25519PrivateKey
    from cryptography.hazmat.primitives.serialization import load_pem_private_key
    fd=os.open(location,os.O_RDONLY | os.O_NOFOLLOW)
    with os.fdopen(fd,"rb") as source:
        details=os.fstat(source.fileno())
        if not stat.S_ISREG(details.st_mode) or details.st_uid!=os.getuid() or details.st_mode & 0o077:
            raise Rejected("VALIDATOR_UNAVAILABLE")
        material=source.read(4097)
    if not 0<len(material)<=4096:
        raise Rejected("VALIDATOR_UNAVAILABLE")
    obj=load_pem_private_key(material,password=None)
    if not isinstance(obj,Ed25519PrivateKey): raise Rejected("VALIDATOR_UNAVAILABLE")
    return obj

def answer(source, private_workspace, site, validator_digest, worker, signer, now_ms):
    header=read_header(source)
    if header["site"]!=site:
        raise Rejected("REQUEST_INVALID")
    with tempfile.TemporaryFile(dir=private_workspace) as staged:
        stage_frame(source,staged,header)
        result=json_decode(worker(staged))
    if not isinstance(result,dict): raise Rejected("VALIDATOR_UNAVAILABLE")
    if set(result)=={"errorCode"}:
        error=result["errorCode"]
        if isinstance(error,str) and error in Rejected.codes:
            raise Rejected(error)
        raise Rejected("VALIDATOR_UNAVAILABLE")
    if set(result)!=RESULT_KEYS or result["zipSha256"]!=header["zipSha256"]:
        raise Rejected("VALIDATOR_UNAVAILABLE")
    if not isinstance(result["profiles"],list) or not 1<=len(result["profiles"])<=8 or any(not isinstance(p,str) for p in result["profiles"]):
        raise Rejected("BUNDLE_OUTSIDE_CONTRACT")
    from types import SimpleNamespace
    verified=SimpleNamespace(sha256=result["zipSha256"],files={"plugin.yaml":result["manifestSha256"]},
        manifest={"id":result["pluginId"],"version":result["version"],"runtimes":[{"id":p} for p in result["profiles"]]},
        profile_artifacts={p:None for p in result["profiles"]})
    if len(verified.profile_artifacts)!=len(result["profiles"]):
        raise Rejected("BUNDLE_OUTSIDE_CONTRACT")
    try:
        receipt=project_receipt(verified,site=site,ticket=header["ticket"],expected_zip_sha256=header["zipSha256"],
            validator_sha256=validator_digest,valid_until_epoch_ms=now_ms()+120_000)
    except IntakeContractError as failure:
        raise Rejected("BUNDLE_OUTSIDE_CONTRACT") from failure
    return {"receipt":receipt,"signature":base64.b64encode(signer.sign(signing_bytes(receipt))).decode("ascii")}

def process_client(peer,private_workspace,site,digest,worker,key):
    peer.settimeout(3)
    with peer.makefile("rb") as source,peer.makefile("wb") as sink:
        try:
            result=answer(source,private_workspace,site,digest,worker,key,lambda:int(time.time()*1000))
        except Rejected as error:
            result={"errorCode":error.code}
        except (OSError,ValueError,TypeError,UnicodeError,RecursionError):
            result={"errorCode":"VALIDATOR_UNAVAILABLE"}
        try:
            write_frame(sink,result)
        except OSError:
            pass

def main():
    parser=argparse.ArgumentParser()
    parser.add_argument("--enable-private-intake-broker",action="store_true")
    parser.add_argument("--socket",type=pathlib.Path,required=True)
    parser.add_argument("--signing-key",type=pathlib.Path,required=True)
    parser.add_argument("--site",required=True)
    parser.add_argument("--image",required=True)
    parser.add_argument("--validator-sha256",required=True)
    args=parser.parse_args()
    if not args.enable_private_intake_broker or not args.socket.is_absolute() or not args.signing_key.is_absolute():
        raise SystemExit("broker is disabled or unconfigured")
    os.umask(0o077)
    directory=args.socket.parent
    if not already_private(directory) or args.socket.exists() or args.socket.is_symlink():
        raise SystemExit("private socket directory required")
    try:
        worker=RootlessPodman(args.image,args.validator_sha256)
        key=private_key(args.signing_key)
    except (OSError,ValueError,Rejected):
        raise SystemExit("isolated validator or signer is unavailable") from None
    with socket.socket(socket.AF_UNIX,socket.SOCK_STREAM) as server:
        server.bind(str(args.socket))
        inode=args.socket.lstat().st_ino
        try:
            args.socket.chmod(0o600)
            server.listen(2)
            while True:
                peer,_=server.accept()
                with peer:
                    process_client(peer,directory,args.site,args.validator_sha256,worker,key)
        finally:
            try:
                if args.socket.lstat().st_ino==inode: args.socket.unlink()
            except FileNotFoundError:
                pass

if __name__=="__main__":
    main()
