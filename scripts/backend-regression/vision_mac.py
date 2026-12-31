# /// script
# requires-python = "==3.11.*"
# dependencies = ["torch==2.16.0", "torchvision==0.29.2", "Pillow==13.0.0", "ultralytics==8.4.265"]
# ///
"""Run the interactive P0 fixture against a separately started vision-mac simulator."""
import argparse
import contextlib
import fcntl
import hashlib
import json
from itertools import chain as concatenate
import os
from pathlib import Path
import pickletools
import platform
import re
import secrets
import shutil
import signal
import socket
import stat
import subprocess
import sys
import tempfile
import time
import zipfile

sys.dont_write_bytecode = True

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / "scripts/vision-mps-chain"))
import run as chain

MODEL_NAME = "yolo26n-pose.pt"
MODEL_RELEASE = "v8.4.0"
CHECKPOINT_VERSION = "8.3.222"
MODEL_URL = f"https://github.com/ultralytics/assets/releases/download/{MODEL_RELEASE}/{MODEL_NAME}"
PRESENT = "c02019c4979c191eb739ddd944445ef408dad5679acab6fd520ef9d434bfbc63"
ABSENT = "f81cc44945b6cd0edadd97be6fb3fa8535a2a6cb5b6b04be42494d117b436257"
MAX_SAMPLE_BYTES = 4 * 1024 * 1024  # Simulator JPEG input limit.


def private_dir(path):
    if (path.is_symlink() or not path.is_dir() or path.stat().st_uid != os.getuid()
            or path.stat().st_mode & 0o077):
        raise ValueError(f"需要当前用户的私有目录 {path}，请先启动模拟器演示")


def publisher(root):
    private_dir(root)
    name = (root / "current").read_text().strip()
    if not re.fullmatch(r"device\.[a-zA-Z0-9]{8}", name):
        raise ValueError("模拟器实例目录无效")
    device = root / name
    private_dir(device)
    for path in (device / "secret", device / "ready.json"):
        if path.is_symlink() or not path.is_file() or path.stat().st_uid != os.getuid():
            raise ValueError("未找到就绪的模拟器，请先启动模拟器演示")
    data = json.loads((device / "ready.json").read_text())
    pid = data.get("pid", 0)
    if (not isinstance(pid, int) or pid <= 1 or data.get("demo") != "vision-mac-v1"
            or data.get("host") != "127.0.0.1" or data.get("consolePort") != 19090
            or data.get("sceneId") != "S1" or data.get("deviceId") != "D1" or data.get("channelId") != "C1"
            or data.get("secretFile") != str(device / "secret")
            or not all(isinstance(data.get(p), int) and 1024 <= data[p] <= 65535 for p in ("httpPort", "rtspPort"))
            or data.get("apiUrl") != f"http://127.0.0.1:{data['httpPort']}"
            or not re.fullmatch(r"vision-D1-C1-[0-9a-f]{8}", data.get("stream", ""))
            or data.get("streamUrl") != f"rtsp://127.0.0.1:{data['rtspPort']}/live/{data['stream']}"):
        raise ValueError("需要同机的 S1/D1/C1 演示流")
    if data.get("material") != "present" or data.get("sourceSha256") != PRESENT:
        raise ValueError("请在模拟器终端输入 1 并回车，等有人画面确认后再启动后端")
    os.kill(pid, 0)
    return device


def trial_sample(directory, name, expected):
    fd = os.open(name, os.O_RDONLY | os.O_NOFOLLOW | os.O_NONBLOCK, dir_fd=directory)
    try:
        info = os.fstat(fd)
        if (not stat.S_ISREG(info.st_mode) or info.st_uid != os.getuid() or info.st_nlink != 1
                or not 0 < info.st_size <= MAX_SAMPLE_BYTES):
            raise ValueError("试运行样本类型或大小异常")
        data = os.read(fd, info.st_size + 1)
    finally:
        os.close(fd)
    if len(data) != info.st_size or hashlib.sha256(data).hexdigest() != expected:
        raise ValueError("试运行样本 SHA-256 不匹配")
    return data


def trial_inputs(run, device):
    # Pin the original desktop resources, never the switching present.jpg / absent.jpg snapshots.
    try:
        directory = os.open(device, os.O_RDONLY | os.O_DIRECTORY | os.O_NOFOLLOW)
        try:
            person = trial_sample(directory, "person-present.jpg", PRESENT)
            empty = trial_sample(directory, "person-absent.jpg", ABSENT)
        finally:
            os.close(directory)
        private_dir(run)
        person_path = run / "trial-person.jpg"
        empty_path = run / "trial-empty.jpg"
        with contextlib.ExitStack() as cleanup:
            for path, data in ((person_path, person), (empty_path, empty)):
                fd = os.open(path, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o400)
                cleanup.callback(path.unlink, missing_ok=True)
                with os.fdopen(fd, "wb") as output:
                    output.write(data)
            cleanup.pop_all()
        # Spring Boot relaxed binding for VisionTemplateTrial.Inputs, scoped to InteractiveIT.
        return {"VOGLANDER_VISIONRUNTIME_TRIAL_PERSONJPEG": str(person_path),
                "VOGLANDER_VISIONRUNTIME_TRIAL_EMPTYJPEG": str(empty_path)}
    except (OSError, ValueError):
        print("固定样本缺失、校验或复制失败，本次不提供模板试运行，继续启动 P0 演示。", file=sys.stderr)
        return {}


def check_media_ports():
    for port in (28082, 28554, 21935, 21000, 28000):
        protocols = (socket.SOCK_STREAM, socket.SOCK_DGRAM) if port in (21000, 28000) else (socket.SOCK_STREAM,)
        for protocol in protocols:
            try:
                with socket.socket(socket.AF_INET, protocol) as probe:
                    probe.bind(("127.0.0.1", port))
            except OSError as error:
                kind = "UDP" if protocol == socket.SOCK_DGRAM else "TCP"
                raise ValueError(f"后端内置 ZLM 无法绑定 127.0.0.1:{port} ({kind})，请检查端口占用") from error


def verify_weights(path):
    if path.is_symlink() or not path.is_file():
        raise ValueError(f"模型必须是普通文件，不能使用软链接 {path}")
    with path.open("rb") as stream:
        if hashlib.file_digest(stream, "sha256").hexdigest() != chain.MODEL_SHA:
            raise ValueError(f"{MODEL_RELEASE} 模型 SHA-256 不匹配，预期 {chain.MODEL_SHA}")
        # Only inspect the pinned archive's metadata. Never unpickle a checkpoint here.
        with zipfile.ZipFile(stream) as archive, archive.open("best/data.pkl") as metadata:
            strings = (value for _, value, _ in pickletools.genops(metadata) if isinstance(value, str))
            for key in strings:
                if key == "version":
                    if next(strings, None) == CHECKPOINT_VERSION:
                        return
                    break
    raise ValueError(f"模型内部版本不匹配，预期 {CHECKPOINT_VERSION}")


def download_weights(output):
    command = ["/usr/bin/curl", "-q", "--fail", "--silent", "--location", "--proto", "=https",
               "--proto-redir", "=https", "--max-redirs", "5", "--connect-timeout", "10",
               "--max-time", "120", "--max-filesize", str(8 * 1024 * 1024), MODEL_URL]
    proxy = {"HTTP_PROXY": "http://127.0.0.1:7890", "HTTPS_PROXY": "http://127.0.0.1:7890",
             "ALL_PROXY": "socks5://127.0.0.1:7890"}
    direct = {k: v for k, v in os.environ.items() if k.upper() not in (*proxy, "NO_PROXY")}
    for env in (direct, direct | proxy | {k.lower(): v for k, v in proxy.items()}):
        output.seek(0)
        output.truncate()
        result = subprocess.run(command, stdout=output, env=env)
        if result.returncode == 0:
            output.flush()
            return
        if result.returncode in (23, 63):  # Local write failure or file exceeds the size bound.
            break
    raise RuntimeError(f"模型下载失败（curl {result.returncode}），检查网络及目录后重试 {MODEL_URL}")


def model(paths):
    paths = iter(paths)
    target = next(paths)
    for path in concatenate((target,), paths):
        if path.name != MODEL_NAME:
            raise ValueError(f"预期模型文件名 {MODEL_NAME}")
        if path.is_symlink() or path.exists():
            try:
                verify_weights(path)
            except ValueError as error:
                raise ValueError(f"{error}。已保留原文件 {path}，请核对后移走异常文件再重试") from error
            print(f"复用已校验的模型 {MODEL_RELEASE} {path}", file=sys.stderr)
            return path

    if target.parent.is_symlink():
        raise ValueError(f"模型下载目录不能是软链接 {target.parent}")
    target.parent.mkdir(mode=0o700, parents=True, exist_ok=True)
    print(f"正在下载 {MODEL_RELEASE} 模型到 {target}", file=sys.stderr)
    with tempfile.NamedTemporaryFile(dir=target.parent, prefix=".yolo26n-", suffix=".part") as temp:
        download_weights(temp)
        verify_weights(Path(temp.name))
        try:
            # Publish only verified bytes. A simultaneous launch may already own the final name.
            os.link(temp.name, target)
        except FileExistsError:
            verify_weights(target)
    print(f"模型版本 {CHECKPOINT_VERSION} 和 SHA-256 已校验", file=sys.stderr)
    return target


def weight_paths():
    yield ROOT.parent / "yolo" / MODEL_NAME
    yield Path.home() / ".voglander/vision-p0/artifacts" / MODEL_NAME
    # A linked worktree may live deeper than the user's other checkouts.
    if (ROOT / ".git").is_file():
        common = subprocess.check_output(["git", "rev-parse", "--path-format=absolute", "--git-common-dir"],
                                         cwd=ROOT, text=True).strip()
        yield Path(common).parent.parent / "yolo" / MODEL_NAME


def command(run, repo):
    settings = Path.home() / ".m2/settings.xml"
    return ["mvn", "-B", "-ntp", "-pl", "voglander-web", "-am", "-Dmaven.compiler.release=17",
            *(["-s", str(settings)] if settings.is_file() else []),
            f"-Duser.home={run}", f"-Dmaven.repo.local={repo}", "-Djacoco.skip=true",
            "-Dtest=io.github.lunasaw.voglander.service.task.VisionMacDemoTest$InteractiveIT#interactive",
            "-Dsurefire.failIfNoSpecifiedTests=false", "test"]


@contextlib.contextmanager
def local_redis(run):
    with contextlib.ExitStack() as probes:
        for var in ("CHAIN_REDIS_PORT", "CHAIN_CLIENT_PORT", "CHAIN_SIP_PORT"):
            sock = probes.enter_context(socket.socket())
            sock.bind(("127.0.0.1", 0))
            os.environ[var] = str(sock.getsockname()[1])
    with (run / "redis.log").open("w") as log:
        redis = subprocess.Popen(["redis-server", "--bind", "127.0.0.1", "--port", os.environ["CHAIN_REDIS_PORT"],
                                  "--dir", run, "--save", "", "--appendonly", "no"],
                                 cwd=run, stdout=log, stderr=log, start_new_session=True)
        try:
            os.environ["CHAIN_REDIS_PID"] = str(redis.pid)
            yield redis
        finally:
            chain.stop(redis)


def serve(run, device, repo):
    password = "Vg7!" + secrets.token_hex(10)
    (run / "ui-input").write_text(password)
    flag = device / "backend.pid"
    samples = trial_inputs(run, device)
    print(f"正在编译并启动演示站点，首次会下载依赖。日志 {run}/backend.log", flush=True)
    with local_redis(run) as redis, (run / "backend.log").open("w") as log:
        process = subprocess.Popen(command(run, repo), cwd=ROOT, env=os.environ | samples,
                                   stdout=log, stderr=log, start_new_session=True)
        try:
            device_pid = json.loads((device / "ready.json").read_text())["pid"]
            while process.poll() is None:
                os.kill(device_pid, 0)
                if redis.poll() is not None or not (device / "ready.json").exists():
                    raise RuntimeError("演示 Redis 或模拟器已停止")
                if password and (run / "ui-ready").is_file():
                    flag.write_text(str(os.getpid()))
                    print("后端已就绪 http://127.0.0.1:19818  内置 ZLM 已运行 (HTTP 28082 / RTSP 28554)，可以启动管理端")
                    print("操作 mps-observer  ·  复核 mps-reviewer  ·  全部权限 admin  ·  无授权 mps-outside")
                    print("四个账号本轮共用的临时密码", password, flush=True)
                    password = None
                time.sleep(.5)
            raise RuntimeError(f"后端已退出，请检查 {run}/backend.log")
        finally:
            flag.unlink(missing_ok=True)
            (run / "ui-input").unlink(missing_ok=True)
            (run / "ui-finished").touch()
            try:
                process.wait(timeout=20 if password is None else 1)
            except subprocess.TimeoutExpired:
                os.killpg(process.pid, signal.SIGTERM)
                chain.stop(process)


def main():
    os.chdir(ROOT)
    os.umask(0o077)
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--prepare-model", action="store_true", help="校验或下载模型并输出绝对路径，不启动服务")
    if parser.parse_args().prepare_model:
        print(model(weight_paths()))
        return
    if (platform.system(), platform.machine()) != ("Darwin", "arm64") or sys.version_info[:2] != (3, 11):
        raise ValueError("请使用 Apple 芯片 Mac 原生终端和 Python 3.11")
    for tool in ("git", "mvn", "redis-server"):
        if not shutil.which(tool):
            raise ValueError(f"缺少 {tool}")
    for key in list(os.environ):
        # Spring also accepts lower-case and dotted property names in the environment.
        name = key.upper().replace(".", "_")
        if name.startswith(("SPRING_", "VOG_", "VOGLANDER_", "CHAIN_")) or name in ("PERSON_JPEG", "ABSENT_JPEG"):
            del os.environ[key]
    java = subprocess.check_output(["/usr/libexec/java_home", "-v", "17"], text=True).strip()
    os.environ.update(JAVA_HOME=java, PATH=java + "/bin:" + os.environ["PATH"])
    root = Path.home() / ".voglander/vision-mac"
    device = publisher(root)
    with (root / "backend.lock").open("a") as lock:
        try:
            fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
            with socket.socket() as probe:
                probe.bind(("127.0.0.1", 19818))
        except OSError as error:
            raise ValueError("另一个演示后端正在准备，或 19818 已被占用") from error
        check_media_ports()
        launch(root, device, model(weight_paths()))


def launch(root, device, weights):
    repo = root / "maven"
    run = Path(tempfile.mkdtemp(prefix="vision-mac-", dir="/tmp"))
    (run / "device").symlink_to(device, target_is_directory=True)
    os.environ.update(VOG_VISION_MAC_DEMO="true", MAC_DEMO_PID=str(os.getpid()), MAC_DEMO_JWT=secrets.token_hex(32),
                      MAC_DEMO_ZLM_SECRET=secrets.token_hex(32), CHAIN_DIR=str(run), CHAIN_MODEL=str(weights),
                      CHAIN_WORKER=str(ROOT / "plugins/vision-runtime/realtime_worker.py"),
                      PYTORCH_ENABLE_MPS_FALLBACK="0", YOLO_OFFLINE="true",
                      YOLO_CONFIG_DIR=str(run / "yolo"), MPLCONFIGDIR=str(run / "mpl"))
    chain.prepare_worker(run)
    if publisher(root) != device:
        raise ValueError("模拟器已更换，请重新启动后端")
    serve(run, device, repo)


def interrupt(signum, frame):
    raise KeyboardInterrupt


if __name__ == "__main__":
    signal.signal(signal.SIGTERM, interrupt)
    signal.signal(signal.SIGHUP, interrupt)
    try:
        main()
    except KeyboardInterrupt:
        print("演示后端已停止")
    except (ValueError, OSError, RuntimeError, subprocess.CalledProcessError) as error:
        sys.exit(f"无法运行演示，{error}")
