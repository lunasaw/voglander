#!/usr/bin/env python3
"""Start or check the local GB28181 stack using the existing database and saved scenes."""
import argparse
import ipaddress
import json
import os
from pathlib import Path
import re
import shutil
import signal
import subprocess as sp
import time
import urllib.request
from xml.etree import ElementTree
import zipfile

VOG = Path(__file__).resolve().parents[1]
ROOT = VOG.parent
HOME = Path.home()
DIST = VOG / ".gb-local"
SIM = ROOT / "device-simulator"
STATE = HOME / "tmp/device-simulator/state-latest"
RELEASE = (HOME / "tmp/device-simulator-releases/current").resolve()
WEB = ROOT / ".worktrees/embedded-zlm/vue-vben-admin"
APP = WEB / "apps/web-antd"
RUN = HOME / "tmp/voglander-gb"
JDK = Path(os.environ.get("GB_JAVA_HOME", "/Library/Java/JavaVirtualMachines/zulu-17.jdk/Contents/Home"))
VOG_PORT, SIP_SERVER, SIP_CLIENT = 19818, 19060, 19061
SIM_PORT, WEB_PORT = 19090, 19666
SIM_ZLM_HTTP, SIM_ZLM_RTP = 29190, 29191
BASELINE_SIP, BASELINE_EVIDENCE = 20060, 20061
BASELINE_ONVIF = range(20010, 20043)
SIM_LISTENERS = range(20100, 21000)
SIM_RTP = range(33100, 33164)
SIM_ZLM_MEDIA = range(33000, 33064)
TALK_RTP = range(33200, 33216)
SIP_MODULES = ("sip-common", "gb28181-common", "gb28181-client", "gb28181-server",
               "gateway-core", "gateway-gb28181", "sip-gateway-spring-boot-starter")
SERVICES = {
    "vog": (VOG_PORT, VOG, DIST / "app.pid", VOG / "voglander-web/logs/app.log"),
    "sim-lab": (BASELINE_EVIDENCE, SIM, RUN / "baseline.pid", RUN / "baseline.log"),
    "sim": (SIM_PORT, SIM, RELEASE / "pid", RELEASE.parent / f"integration-logs/{SIM_PORT}.out.log"),
    "web": (WEB_PORT, APP, RUN / "vite.pid", RUN / "vite.log"),
}
HTTP = urllib.request.build_opener(urllib.request.ProxyHandler({}))
# Required TCP, required UDP, optional listeners allocated for devices or active streams.
PORTS = {
    "vog": ({VOG_PORT, SIP_SERVER, SIP_CLIENT}, {SIP_SERVER, SIP_CLIENT}, ()),
    "vog-zlm": ({21000, 21935, 28000, 28082, 28554}, {21000, 28000}, (range(32000, 32064),)),
    "sim-lab": ({BASELINE_EVIDENCE, BASELINE_SIP}, {BASELINE_SIP}, ()),
    "sim": ({SIM_PORT}, set(), (SIM_LISTENERS, SIM_RTP, BASELINE_ONVIF)),
    "sim-zlm": ({SIM_ZLM_HTTP, SIM_ZLM_RTP}, {SIM_ZLM_RTP}, (SIM_ZLM_MEDIA,)),
    "web": ({WEB_PORT}, set(), ()),
}


def simulator_preset():
    """Load the simulator repository's fixed ports without executing shell commands."""
    path = SIM / "examples/gb-local.env"
    preset = {}
    for line in path.read_text().splitlines():
        if not line or line.startswith("#"):
            continue
        key, sep, value = line.partition("=")
        if not sep or not re.fullmatch(r"DS_[A-Z0-9_]+", key) or key in preset or not value:
            raise ValueError(f"Invalid preset entry in {path}")
        preset[key] = value
    expected = {
        "DS_HTTP_PORT": str(SIM_PORT),
        "DS_ZLM_HTTP_PORT": str(SIM_ZLM_HTTP),
        "DS_ZLM_RTP_PORT": str(SIM_ZLM_RTP),
        "DS_V2_LISTEN_PORT_RANGE": f"{SIM_LISTENERS[0]}-{SIM_LISTENERS[-1]}",
        "DS_V2_RTP_PORT_RANGE": f"{SIM_RTP[0]}-{SIM_RTP[-1]}",
        "DS_ZLM_RTP_PORT_RANGE": f"{SIM_ZLM_MEDIA[0]}-{SIM_ZLM_MEDIA[-1]}",
        "DS_V2_ENABLED": "1",
        "DS_V2_START_SCENES": "S2,S3,S4",
    }
    for key, required in expected.items():
        if preset.get(key) != required:
            raise ValueError(f"Expected {key}={required} in {path}")
    return preset


def lan_ip():
    """Only advertise an attached private address. DHCP changes take effect on restart."""
    interface = os.environ.get("GB_LAN_INTERFACE", "en0")
    if not interface:
        return None
    out = sp.run(["/usr/sbin/ipconfig", "getifaddr", interface], text=True, capture_output=True)
    if out.returncode or not out.stdout.strip():
        return None
    address = ipaddress.IPv4Address(out.stdout.strip())
    for block in ("192.168.0.0/16", "10.0.0.0/8", "172.16.0.0/12"):
        if address in ipaddress.ip_network(block):
            return str(address)
    return None


def owners(port):
    result = sp.run(["lsof", "-nP", "-t", "-a", "-iTCP:" + str(port), "-sTCP:LISTEN"],
                    capture_output=True, text=True, check=False)
    if result.returncode not in (0, 1) or result.stderr:
        raise RuntimeError("Cannot verify listeners on port " + str(port))
    return {int(x) for x in result.stdout.split()}


def simulator_talk_channels():
    """Explicit local opt-in, limited to the selected device/channel pairs."""
    path = DIST / "talk-channels"
    if not path.is_file():
        return ""
    targets = path.read_text().split()
    if not all(re.fullmatch(r"[0-9]{20}/[0-9]{20}", target) for target in targets):
        raise RuntimeError("Invalid .gb-local/talk-channels entry, expected deviceId/channelId")
    return ",".join(targets)


def sip_release():
    props = ElementTree.parse(VOG / "pom.xml").find("{*}properties")
    version = props.findtext("{*}gb28181-proxy.version")
    if not re.fullmatch(r"[0-9]+\.[0-9]+\.[0-9]+", version or "") or version != props.findtext("{*}sip-gateway.version"):
        raise RuntimeError("Expected matching SIP release versions in pom.xml")
    return version


def check_sip_bundle(entries, mode=None):
    """Reject missing or mixed libraries before stopping a working instance."""
    snapshot = "1.8.13-event-v1-SNAPSHOT"
    prefixes = tuple(f"BOOT-INF/lib/{name}-" for name in SIP_MODULES)
    actual = sorted(name for name in entries if name.startswith(prefixes) and name.endswith(".jar"))
    release = sip_release()
    bundles = {"release": (release, release), "workspace": (release, release), "pinned": (snapshot, "1.8.13")}
    # Keep rollback to known existing jars separate from validating a newly built candidate.
    if mode is None:
        bundles.update(previous=("1.8.14", "1.8.14"), legacy=(snapshot, snapshot))
    for kind, (common, sdk) in bundles.items():
        if mode is not None and mode != kind:
            continue
        expected = sorted(f"BOOT-INF/lib/{name}-{common if name == 'sip-common' else sdk}.jar"
                          for name in SIP_MODULES)
        if actual == expected:
            return
    raise RuntimeError("Unsupported or incomplete SIP SDK in the local Voglander bundle")


def preflight(key):
    """Check the local deployment before taking down a running service."""
    if key == "vog":
        if not (DIST / "voglander.jar").is_file():
            raise RuntimeError(f"Missing {DIST}/voglander.jar, see docs/development/gb-local-integration.md")
        simulator_talk_channels()
        settings = HOME / ".voglander/sip-settings"
        if settings.exists():
            # SipBusinessSettingsBootstrap gives the stored port precedence over the CLI.
            with settings.open() as stream:
                if [stream.readline() for _ in range(3)][-1].strip() != str(SIP_SERVER):
                    raise RuntimeError(f"Set the SIP server port to {SIP_SERVER} in Voglander first")
        with zipfile.ZipFile(DIST / "voglander.jar") as package:
            package.getinfo("BOOT-INF/classes/embedded-zlm/macos-arm64/MediaServer")
            check_sip_bundle(package.namelist())
    elif key in ("sim", "sim-lab"):
        simulator_preset()
        if not STATE.is_dir():
            raise RuntimeError(f"Missing simulator state at {STATE}")
        classes = RELEASE / "build/target/classes/io/github/lunasaw/devicesimulator"
        if key == "sim-lab" and (not (classes / "peer/SipLabPeer.class").is_file()
                                 or not (RELEASE / "fixture.pass").is_file()):
            raise RuntimeError("Missing the simulator baseline peer or its local fixture")
        if not (classes / "v2/adapter/RtpSockets.class").is_file() or not (JDK / "bin/java").is_file():
            raise RuntimeError("Missing port-aware simulator release or Java 17")
    elif not (WEB / "node_modules/vite/bin/vite.js").is_file() or not shutil.which("node"):
        raise RuntimeError("Missing frontend dependencies or Node.js")


def check_ports(key, pid, report=True):
    result = sp.run(["lsof", "-nP", "-a", "-p", str(pid), "-i", "-F", "PnT"],
                    capture_output=True, text=True)
    tcp, udp, ranges = PORTS[key]
    valid = result.returncode == 0 and not result.stderr
    for proto, required in (("TCP", tcp), ("UDP", udp)):
        actual = set()
        for entry in re.split(r"(?m)^f\d+\n", result.stdout):
            if f"P{proto}\n" not in entry or "->" in entry or (proto == "TCP" and "TST=LISTEN" not in entry):
                continue
            bound = re.search(r"(?m)^n.*:(\d+)$", entry)
            if bound:
                actual.add(int(bound[1]))
        allowed = (TALK_RTP,) if (key, proto) == ("vog", "UDP") else ranges
        extra = {p for p in actual - required if not any(p in r for r in allowed)}
        missing = required - actual
        if report and (actual or missing):
            print(f"  {key} {proto}", *sorted(actual))
        if extra or missing:
            if report:
                print(f"  {proto} unexpected {sorted(extra)}, missing {sorted(missing)}")
            valid = False
    if key + "-zlm" in PORTS:
        child = sp.run(["pgrep", "-P", str(pid), "-x", "MediaServer"], capture_output=True, text=True)
        if not child.stdout.strip().isdigit():
            if report:
                print("  expected one embedded MediaServer")
            return False
        valid = check_ports(key + "-zlm", int(child.stdout), report) and valid
    return valid


def stop_owned(pid, port, cwd):
    info = sp.check_output(["lsof", "-a", "-p", str(pid), "-d", "cwd", "-Fn"], text=True)
    if owners(port) != {pid} or "n" + str(cwd.resolve()) not in info.splitlines():
        raise RuntimeError("Process identity changed, keeping it running")
    os.kill(pid, signal.SIGTERM)
    # Tomcat can drain long-lived SSE requests for 30s before SIP and ZLM shut down.
    for _ in range(360):
        if not owners(port):
            try:
                os.kill(pid, 0)
            except ProcessLookupError:
                return
        time.sleep(0.2)
    raise RuntimeError("Timed out waiting for application shutdown")


def command(key):
    env = os.environ.copy()
    if key == "vog":
        # Local GB relay exercise uses real responses from the shared simulator.
        env.setdefault("VOGLANDER_CASCADE_QUERY_DETAILS_ENABLED", "true")
        # With simultaneous SIP registrations a deferred read-to-write upgrade can
        # fail immediately under WAL. Acquire the writer lock at transaction start.
        env.setdefault("SPRING_DATASOURCE_DYNAMIC_DATASOURCE_MASTER_URL",
                       "jdbc:sqlite:app.db?journal_mode=WAL&busy_timeout=5000&foreign_keys=on&transaction_mode=IMMEDIATE")
        address = lan_ip() or "127.0.0.1"
        return ["/usr/bin/java", "-jar", str(DIST / "voglander.jar"),
                "--spring.profiles.active=prod,repo,inte", f"--server.port={VOG_PORT}",
                "--voglander.site-id=voglander-local",
                "--voglander.gb-talk.channels=" + simulator_talk_channels(),
                "--voglander.gb-talk.bind-ip=127.0.0.1", "--voglander.gb-talk.media-ip=127.0.0.1",
                f"--voglander.gb-talk.port-range={TALK_RTP.start}-{TALK_RTP.stop - 1}",
                "--voglander.gb-talk.reverse-broadcast=true",
                "--local.zlm.embedded.lan-ip=" + address,
                "--server.address=0.0.0.0", f"--local.sip.server.port={SIP_SERVER}",
                f"--local.sip.client.port={SIP_CLIENT}", "--local.sip.client.domain=" + (env.get("LOCAL_SIP_CLIENT_DOMAIN") or address),
                "--sip.server.listen-ip=0.0.0.0", "--sip.client.listen-ip=0.0.0.0"], env
    if key == "sim-lab":
        # The lab peer must run in its own JVM. No baseline identities are sent to Voglander.
        target = RELEASE / "build/target"
        return [str(JDK / "bin/java"), "-Xmx256m", "-cp",
                str(target / "classes") + os.pathsep + str(target / "lib/*"),
                "io.github.lunasaw.devicesimulator.peer.SipLabPeer", str(BASELINE_SIP), str(BASELINE_EVIDENCE),
                "34020000002000000001", str(RELEASE / "fixture.pass")], env
    if key == "sim":
        lib = RELEASE / "build/target/lib"
        for name in ("DS_GB_LAB_PORT", "DS_GB_LAB_PORTS", "DS_ZLM_API_URL"):
            env.pop(name, None)
        env.update(simulator_preset())
        for name in ("DEVICE_SIMULATOR_SIP_DEVICE_PASSWORDS_FILE", "DS_ONVIF_RTSP_MAIN", "DS_ONVIF_RTSP_SUB"):
            env.pop(name, None)
        env.update(DS_GB_LAB_PORT=str(BASELINE_SIP), DEVICE_SIMULATOR_SIP_SERVER_ID="34020000002000000001",
                   DEVICE_SIMULATOR_SIP_PASSWORD_FILE=str(RELEASE / "fixture.pass"),
                   DS_BASELINE_ONVIF_PORT=str(BASELINE_ONVIF[0]), DS_BASELINE_RTSP_PORT=str(BASELINE_ONVIF[-1]))
        env["DS_V2_CONSOLE_IP"] = lan_ip() or ""
        env.update(DS_STATE_DIR=str(STATE),
                   DS_MEDIA_DECODER="auto", DS_SINGLE_DEMO="1", DS_NATIVE_ENABLED="1",
                   DS_NATIVE_ALLOW_NON_LINUX="1", DS_NATIVE_RELEASE_ONLY="1",
                   DS_NATIVE_JAVA_HOME=str(JDK),
                   DS_NATIVE_RUNNER=str(RELEASE / "loadtest/native-sip/run-native-tcp.sh"),
                   DS_NATIVE_FIXTURE_PASSWORD_FILE=str(RELEASE / "fixture.pass"),
                   DS_NATIVE_SDK_CLASSPATH=os.pathsep.join(map(str, sorted(lib.glob("*.jar")))))
        return [str(JDK / "bin/java"), "-XX:MaxRAMPercentage=35.0", "-cp",
                str(lib.parent / "classes") + os.pathsep + str(lib / "*"),
                "io.github.lunasaw.devicesimulator.web.Main"], env
    env["npm_lifecycle_script"] = "pnpm vite --mode development"
    env.update(VITE_PORT=str(WEB_PORT), VITE_NITRO_MOCK="false")
    return [shutil.which("node") or "node", str(WEB / "node_modules/vite/bin/vite.js"),
            "--mode", "development", "--port", str(WEB_PORT), "--strictPort"], env


def healthy(key, port):
    path = {"vog": "/actuator/health", "sim": "/lab", "sim-lab": "/api/evidence", "web": "/device/list"}[key]
    try:
        with HTTP.open("http://127.0.0.1:" + str(port) + path, timeout=3) as response:
            if key == "sim-lab":
                return json.load(response).get("protocol") == "GB28181"
            if key == "vog":
                return json.load(response).get("status") == "UP"
            return response.status == 200 and "html" in response.headers.get_content_type()
    except (OSError, ValueError):
        return False


def start(key):
    port, cwd, pidfile, logfile = SERVICES[key]
    if owners(port):
        raise RuntimeError(f"{key} port {port} occupied")
    args, env = command(key)
    logfile.parent.mkdir(exist_ok=True, parents=True)
    with logfile.open("ab") as out:
        if key == "vog":
            (DIST / "start.offset").write_text(str(out.tell()) + "\n")
        proc = sp.Popen(args, cwd=cwd, env=env, stdin=sp.DEVNULL, stdout=out,
                        stderr=sp.STDOUT, start_new_session=True, close_fds=True)
    pidfile.write_text(str(proc.pid) + "\n")
    print(key, "starting", proc.pid, port, flush=True)
    for _ in range(120):
        if proc.poll() is not None:
            break
        # HTTP can be ready while ZLM is still starting or a transient UDP socket is open.
        if healthy(key, port) and owners(port) == {proc.pid} and check_ports(key, proc.pid, report=False):
            print(key, "ready", port, flush=True)
            return
        time.sleep(0.6)
    if proc.poll() is None:
        check_ports(key, proc.pid)
    raise RuntimeError(f"{key} failed readiness check, see {logfile}")


def main():
    os.umask(0o077)
    RUN.mkdir(exist_ok=True, parents=True)
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("action", choices=["start", "status", "restart"])
    parser.add_argument("service", nargs="?", default="all", choices=[*SERVICES, "all"])
    opts = parser.parse_args()
    selected = list(SERVICES) if opts.service == "all" else [opts.service]
    if opts.service == "sim":
        selected.insert(0, "sim-lab")
    if opts.action != "status":
        for key in selected:
            preflight(key)
    if opts.action == "restart":
        for key in reversed(selected):
            port, cwd, pidfile, _ = SERVICES[key]
            if owners(port):
                stop_owned(int(pidfile.read_text()), port, cwd)
    ok = True
    for key in selected:
        port, cwd, pidfile, _ = SERVICES[key]
        if opts.action != "status" and not owners(port):
            start(key)
        pid = int(pidfile.read_text()) if pidfile.exists() else None
        up = owners(port) == {pid} and healthy(key, port) and check_ports(key, pid)
        print(key, port, "UP" if up else "NOT READY", pid)
        ok = ok and up
    raise SystemExit(0 if ok else 1)


if __name__ == "__main__":
    main()
