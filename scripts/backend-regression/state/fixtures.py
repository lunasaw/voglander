"""Start only private, non-published, disposable instances. All peers share network=none."""
import os
import re
import secrets
import shutil
import subprocess
from contextlib import contextmanager

from selection import HERE, require

SUITE = HERE.parent
KITS = SUITE / 'runner/kits'
JDK = 'maven:3.9.11-eclipse-temurin-17'


def docker(*args, **kwargs):
    return subprocess.check_output(['docker', *args], timeout=45, **kwargs)


def bash(path, *args, cwd=None, env=None):
    subprocess.run(['bash', str(path), *args], cwd=cwd, env=env, check=True, timeout=210)


def start_core(name, env):
    docker('run', '--pull=never', '-d', '--rm', '--network', 'none', '--name', name + '-redis',
           '--tmpfs', '/data:rw,nosuid,noexec,size=32m', 'redis:7.2.11-alpine',
           'redis-server', '--save', '', '--appendonly', 'no')
    shared = ['--pull=never', '-d', '--network', 'container:' + name + '-redis']
    peer = KITS / 'core/zlm.cjs'
    docker('run', *shared, '--name', name + '-zlm', '-v', f'{peer}:/peer.cjs:ro', env['VGL_NODE'], 'node', '/peer.cjs')
    docker('run', *shared, '--name', name, '--memory', '1250m', '--cpus', '2',
           '-v', env['VGL_JAR'] + ':/candidate.jar:ro', '-w', '/runtime', '-e', 'TOKEN_SECRET',
           '-v', f'{HERE}/commands.xml:/commands.xml:ro',
           '-e', 'VOGLANDER_BOOTSTRAP_ADMIN_PASSWORD', JDK, 'java', '-XX:TieredStopAtLevel=1',
           '-Xmx765m', '-XX:ActiveProcessorCount=2', '-jar', '/candidate.jar', '--server.port=19091',
           '--local.sip.client.ip=127.0.0.1', '--logging.config=file:/commands.xml', env=env)
    bash(KITS / 'coverage-1213/ready.sh', name)


@contextmanager
def fixture(key, folder):
    env = dict(os.environ, TOKEN_SECRET=secrets.token_hex(40), QA_PASSWORD='Qa7!' + secrets.token_hex(16))
    env.update(VOGLANDER_BOOTSTRAP_ADMIN_PASSWORD=env['QA_PASSWORD'], qaPassword=env['QA_PASSWORD'],
               CANDIDATE_JAR=env['VGL_JAR'])
    for k in ['mapSecA', 'mapSecB', 'mapRoute']:
        env[k] = secrets.token_hex(16)
    prefix = {'onvif': 'v4on-', 'gb': 'v4gb-', 'cloud': 'v4clip-'}.get(key, 'bs-state-')
    name = prefix + secrets.token_hex(6)
    require(not docker('ps', '-aq', '--filter', 'name=' + name).strip() and
            not docker('volume', 'ls', '-q', '--filter', 'name=' + name).strip(), 'Existing namespace')
    volumes = []
    try:
        if key == 'core':
            start_core(name, env)
        elif key == 'gb':
            bash('start.sh', name, cwd=KITS / 'gb', env=env)
            docker('exec', '-i', name + '-peer', 'sh', '-ec', 'cat >/tmp/watch.py',
                   input=(KITS / 'gb/watch.py').read_bytes())
            docker('exec', '-d', '-e', 'QA_PASSWORD', name + '-peer', 'sh', '-ec',
                   'python /tmp/watch.py >/tmp/watch-log 2>&1 || touch /tmp/watch-err', env=env)
        elif key == 'onvif':
            work = folder / 'work/onvif'
            work.mkdir(parents=True)
            for file in ['runtime.sh', 'peer.cjs']:
                shutil.copyfile(KITS / 'onvif' / file, work / file)
            shutil.copytree(KITS / 'coverage-1213', folder / 'coverage-1213')
            runtime = work / 'runtime.sh'
            source = runtime.read_text()
            marker = 'nodeimg=node:24-bookworm-slim'
            require(source.count(marker) == 1 and re.fullmatch(r'sha256:[0-9a-f]{64}', env['VGL_NODE']),
                    'Expected a single local Node image in the ONVIF fixture')
            runtime.write_text(source.replace(marker, 'nodeimg=' + env['VGL_NODE']))
            volumes = [name + '-recording', name + '-data']
            bash('runtime.sh', name, 'start', cwd=work, env=env)
            env['qaPassword'] = docker('exec', name, 'printenv', 'VOGLANDER_BOOTSTRAP_ADMIN_PASSWORD').decode().strip()
            env['qaCameraPassword'] = docker('exec', name + '-cam', 'printenv', 'ONVIF_LAB_PASSWORD').decode().strip()
        elif key == 'cloud':
            # Give the sealed clip fixture a known namespace so cleanup also covers startup timeout.
            work = folder / 'cloud'
            shutil.copytree(KITS / 'cloud', work)
            (work / 'clips').chmod(0o755)
            for clip in (work / 'clips').glob('*.mp4'):
                clip.chmod(0o644)
            volumes = [name + '-data']
            bash('-c', 'source runtime.sh; name="$1"; net="$name-net"; vol="$name-data"; '
                 'out="$PWD"; start_cloud_fixture; trap - EXIT', 'cloud', name, cwd=work, env=env)
            env['qaPassword'] = docker('exec', name, 'printenv', 'VOGLANDER_BOOTSTRAP_ADMIN_PASSWORD').decode().strip()
        else:
            require(key in ('settings', 'network', 'corrupt', 'map'), 'Unknown fixture')
            bash('start.sh', name, 'negative' if key == 'network' else 'main', cwd=KITS / 'settings', env=env)
            if key == 'corrupt':
                docker('exec', name, 'sh', '-ec', 'mkdir -p /runtime/home/.voglander; cd /runtime/home/.voglander; '
                       'for f in sip-settings amap-settings amap-settings.route; do printf broken >"$f"; done')
        net = name + ('-net' if key in ('cloud', 'onvif') else '-redis')
        network = docker('inspect', '-f', '{{.HostConfig.NetworkMode}}', net).strip()
        namespace = docker('inspect', '-f', '{{.Id}}', net).strip()
        require(network == b'none' and docker('inspect', '-f', '{{.HostConfig.NetworkMode}}', name).strip()
                == b'container:' + namespace, 'Isolation mismatch')
        (folder / 'isolation').write_bytes(network + b' ' + namespace + b'\n')
        yield name, env
    finally:
        names = [name + suffix for suffix in ('-runner', '-seed', '', '-cam', '-rest', '-ingest', '-peer', '-zlm', '-redis', '-net')]
        subprocess.run(['docker', 'rm', '-fv', *names], stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
        if volumes:
            subprocess.run(['docker', 'volume', 'rm', *volumes], stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
        require(not docker('ps', '-aq', '--filter', 'name=' + name).strip() and
                not docker('volume', 'ls', '-q', '--filter', 'name=' + name).strip(), 'Cleanup failed')
        (folder / 'clean').touch()
