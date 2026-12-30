"""Run a packaged Voglander P0 acceptance session on loopback."""
import argparse
import hashlib
import http.client
import http.server
import importlib.util
import json
import os
from pathlib import Path
import platform
import select
import secrets
import shutil
import signal
import socket
import subprocess
import sys
import tempfile
import threading
import time
from urllib.parse import urlsplit

ROOT = Path(__file__).resolve().parent
DEVICE = ROOT / "device/scripts/vision-zlm-smoke.sh"
MEDIA = ROOT / "device/materials"
HOST = "127.0.0.1"
MODES = {"ui": "VisionUiFixture", "manual": "VisionUiFixture", "product": "VisionPipelineMpsChainTest",
         "scheduled": "VisionScheduledMpsChainTest", "controlled": "VisionMpsChainTest",
         "restart": "VisionRestartFixture", "check": "check"}
spec = importlib.util.spec_from_file_location("chain", ROOT / "run.py")
chain = importlib.util.module_from_spec(spec)
spec.loader.exec_module(chain)


def sha(path):
    with path.open("rb") as f:
        return hashlib.file_digest(f, "sha256").hexdigest()


def verify():
    count = 0
    for line in (ROOT / "SHA256SUMS").read_text().splitlines():
        digest, name = line.split("  ", 1)
        if sha(ROOT / name) != digest:
            raise ValueError("文件校验失败 " + name)
        count += 1
    if sha(ROOT / "yolo26n-pose.pt") != chain.MODEL_SHA:
        raise ValueError("模型摘要与验收版本不同")
    print(f"已校验 {count} 个文件")


def configure(run, args):
    os.umask(0o077)
    os.chdir(run)
    # ZLM only accepts a plain absolute ffmpeg path. The archive itself can be
    # extracted into a directory with spaces or non-ASCII characters.
    shutil.copytree(ROOT / "bin", run / "bin")
    os.environ.clear()
    os.environ.update(HOME=str(run), TMPDIR=str(run), LANG="en_US.UTF-8", JAVA_HOME=str(ROOT / "jdk"),
                      PATH=f"{run}/bin:{ROOT}/jdk/bin:/usr/bin:/bin:/usr/sbin:/sbin",
                      PYTORCH_ENABLE_MPS_FALLBACK="0", YOLO_OFFLINE="true", YOLO_CONFIG_DIR=str(run / "yolo"),
                      MPLCONFIGDIR=str(run / "mpl"), VOG_TEST_MPS_CHAIN="true", TOKEN_SECRET=secrets.token_hex(32),
                      CHAIN_DIR=str(run), CHAIN_DEVICE=str(DEVICE), CHAIN_MODEL=str(ROOT / "yolo26n-pose.pt"),
                      CHAIN_WORKER=str(ROOT / "realtime_worker.py"), KIT_MODE=args.mode, KIT_API_PORT=str(args.api))
    cp = (ROOT / "backend/classpath.txt").read_text().splitlines()
    if ":" in str(ROOT):
        raise ValueError("请解压到不含英文冒号的目录")
    return ["java", "-XX:ActiveProcessorCount=4", "-Xmx1200m", "-Duser.home=" + str(run),
            "-Djava.io.tmpdir=" + str(run), "-cp", ":".join(str(ROOT / "backend" / p) for p in cp),
            "Pilot", MODES[args.mode]]


def check(run, command):
    subprocess.run(command, check=True)
    subprocess.run(["redis-server", "--version"], check=True)
    subprocess.run(["javac", "-proc:none", "-encoding", "UTF-8", "-cp",
                    str(ROOT / "device/target/*") + ":" + str(ROOT / "device/target/lib/*"),
                    "-d", run, DEVICE.with_name("VisionZlmSmoke.java")], check=True)
    encoders = subprocess.check_output(["ffmpeg", "-hide_banner", "-encoders"], text=True)
    if " libx264 " not in encoders:
        raise ValueError("缺少 H.264 编码器")
    movies = 0
    for line in (MEDIA / "index.tsv").read_text().splitlines():
        key, _, still, video = line.split("\t")
        if sha(MEDIA / (key + ".jpg")) != still:
            raise ValueError(key)
        if video == "-":
            continue
        path = MEDIA / (key + ".mp4")
        if sha(path) != video:
            raise ValueError(key)
        subprocess.run(["ffmpeg", "-nostdin", "-v", "error", "-xerror", "-i", path, "-f", "null", "-"], check=True)
        movies += 1
    print(f"内置视频可解码 {movies} 段。JDK、后端及模拟器类、Redis、FFmpeg 和 MPS 检查通过。")


def handler(web, api):
    class Proxy(http.server.SimpleHTTPRequestHandler):
        def __init__(self, *args):
            super().__init__(*args, directory=str(ROOT / "web"))

        def log_message(self, *args):
            pass

        def dispatch(self):
            if self.headers.get("Host") != f"{HOST}:{web}":
                return self.send_error(403)
            path = urlsplit(self.path).path
            if not path.startswith("/api/"):
                if self.command not in ("GET", "HEAD"):
                    return self.send_error(405)
                if not Path(self.translate_path(path)).is_file():
                    self.path = "/index.html"
                return super().do_HEAD() if self.command == "HEAD" else super().do_GET()
            if self.headers.get("Origin") not in (None, f"http://{HOST}:{web}"):
                return self.send_error(403)
            if "Transfer-Encoding" in self.headers:
                return self.send_error(400)
            size = int(self.headers.get("Content-Length", "0"))
            if not 0 <= size <= 16 * 1024 * 1024:
                return self.send_error(413)
            skip = {"host", "connection", "transfer-encoding", "keep-alive", "upgrade", "origin"}
            headers = {k: v for k, v in self.headers.items() if k.lower() not in skip}
            conn = http.client.HTTPConnection(HOST, api, timeout=120)
            try:
                # /api/api/v1/vision/... -> /api/v1/vision/... exactly as in web-antd.
                conn.request(self.command, self.path[4:], self.rfile.read(size) if size else None, headers)
                response = conn.getresponse()
                self.send_response(response.status)
                for k, v in response.getheaders():
                    if k.lower() not in skip:
                        self.send_header(k, v)
                self.end_headers()
                while chunk := response.read1(65536):
                    self.wfile.write(chunk)
            except (BrokenPipeError, ConnectionResetError):
                pass
            except ConnectionRefusedError:
                self.send_error(502)
            finally:
                conn.close()

        do_GET = do_HEAD = do_POST = do_PUT = do_PATCH = do_DELETE = do_OPTIONS = dispatch
    return Proxy


def interactive(run, args, command):
    password = secrets.token_urlsafe(18)
    (run / "ui-input").write_text(password)
    with http.server.ThreadingHTTPServer((HOST, args.web), handler(args.web, args.api)) as server, \
            (run / "backend.log").open("wb") as log:
        process = subprocess.Popen(command, stdout=log, stderr=subprocess.STDOUT)
        try:
            for _ in range(900):
                if process.poll() is not None:
                    raise RuntimeError(f"后端启动失败，见 {run}/backend.log")
                if (run / "ui-ready").exists():
                    break
                time.sleep(.2)
            else:
                raise TimeoutError("后端初始化超时")
            threading.Thread(target=server.serve_forever, daemon=True).start()
            print(f"入口 http://{HOST}:{args.web}/vision/pipeline   后端 {HOST}:{args.api}")
            print("管理 admin  ·  操作 mps-observer  ·  复核 mps-reviewer  ·  无授权 mps-outside")
            print("本轮临时密码", password)
            print("先由操作员选择 MPS Camera 预览并启动。首帧显示有人后再切换。"
                  if args.mode == "ui" else "请先以 admin 发布模板并为操作和复核账号分配权限。")
            print("本窗口输入 a 切无人，p 切有人，q 停止。每次等待页面更新。")
            while process.poll() is None:
                if not select.select([sys.stdin], [], [], 1)[0]:
                    continue
                key = sys.stdin.readline()
                if not key or key.strip() == "q":
                    break
                if key.strip() in ("a", "p"):
                    source = "absent" if key.strip() == "a" else "present"
                    subprocess.run([DEVICE, "switch", run / "device", source],
                                   check=True, timeout=35, stdout=subprocess.DEVNULL)
                    print("机位已切换为" + ("无人" if source == "absent" else "有人"))
            if process.poll() is not None:
                raise RuntimeError(f"后端退出，见 {run}/backend.log")
        finally:
            (run / "ui-finished").touch()
            try:
                process.wait(timeout=25)
            except subprocess.TimeoutExpired:
                chain.stop(process)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("mode", choices=MODES, nargs="?", default="ui")
    parser.add_argument("--web", type=int, default=19666)
    parser.add_argument("--api", type=int, default=19818)
    args = parser.parse_args()
    if (platform.system() != "Darwin" or platform.machine() != "arm64"
            or int(platform.mac_ver()[0].split(".")[0]) < 26):
        parser.error("此包适用于运行 macOS 26 或更新系统的 Apple Silicon Mac")
    if args.mode in ("ui", "manual"):
        if args.web == args.api:
            parser.error("前后端端口不能相同")
        for port in (args.web, args.api):
            if not 1024 <= port <= 65535:
                parser.error("请选择 1024 到 65535 之间的端口")
            with socket.socket() as probe:
                try:
                    probe.bind((HOST, port))
                except OSError:
                    parser.error(f"端口 {port} 已占用。可用 --web 和 --api 指定其他空闲端口。")
    print("正在检查交付包…")
    verify()
    # check never starts a service. Real sessions keep evidence only in a private temporary directory.
    if args.mode == "check":
        with tempfile.TemporaryDirectory(prefix="vog-check-", dir="/tmp") as tmp:
            run = Path(tmp)
            command = configure(run, args)
            chain.prepare_worker(run)
            check(run, command)
        return
    run = Path(tempfile.mkdtemp(prefix="v0ui-", dir="/tmp"))
    print("本轮私有数据目录", run)
    command = configure(run, args)
    chain.prepare_worker(run)
    print("正在启动独立缓存和回环模拟机位…")
    try:
        with chain.dependencies(run, DEVICE) as pid:
            os.environ["CHAIN_REDIS_PID"] = str(pid)
            if args.mode in ("ui", "manual"):
                interactive(run, args, command)
            else:
                for phase in range(1, 3 if args.mode == "restart" else 2):
                    os.environ["RESTART_PHASE"] = str(phase)
                    with (run / f"scenario-{phase}.log").open("wb") as log:
                        subprocess.run(command, check=True, timeout=480, stdout=log, stderr=subprocess.STDOUT)
                print("PASS", args.mode)
    finally:
        (run / "ui-input").unlink(missing_ok=True)
        shutil.rmtree(run / "bin", ignore_errors=True)


if __name__ == "__main__":
    def stop_session(*_):
        raise KeyboardInterrupt
    signal.signal(signal.SIGTERM, stop_session)
    signal.signal(signal.SIGHUP, stop_session)
    try:
        main()
    except KeyboardInterrupt:
        print("已请求停止本轮演示。")
