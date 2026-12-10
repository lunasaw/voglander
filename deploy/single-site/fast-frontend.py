#!/usr/bin/env python3
"""Fast-swap static frontend assets on one pre-existing isolated single-site target."""
import argparse
import fcntl
import hashlib
import json
import os
from pathlib import Path
import re
import shlex
import shutil
import stat
import subprocess
import sys
import tempfile
import time
from urllib.request import HTTPRedirectHandler, ProxyHandler, build_opener

HTML_ROOT = '/usr/share/nginx/html'
MAX_INDEX_BYTES = 1024 * 1024


def validate_target(project, port):
    if not re.fullmatch(r'vg-fast-[a-z0-9][a-z0-9_-]{0,38}', project):
        raise ValueError('project must be a dedicated vg-fast-* Compose project')
    if not 18100 <= port <= 65535:
        raise ValueError('edge port must be 18100..65535; 18080 is never accepted')


def validate_compose_ports(ports, edge):
    if len(ports) != 1:
        raise ValueError('frontend must publish precisely one edge port')
    port = ports[0]
    if (port.get('host_ip') != '127.0.0.1' or port.get('protocol', 'tcp') != 'tcp'
            or str(port.get('target')) != '8080' or str(port.get('published')) != str(edge)):
        raise ValueError('frontend edge must be the requested 127.0.0.1:<edge>:8080/tcp')


def dist_manifest(root):
    if root.is_symlink() or not root.is_dir():
        raise ValueError('frontend dist must be a real directory')
    digest = hashlib.sha256()
    index_hash = None
    js_count = total = 0
    files = []
    for dirpath, directories, names in os.walk(root, followlinks=False):
        for dirname in directories:
            if (Path(dirpath) / dirname).is_symlink():
                raise ValueError('frontend dist cannot contain symbolic links')
        for name in names:
            file = Path(dirpath) / name
            relative = file.relative_to(root).as_posix()
            info = file.lstat()
            if not stat.S_ISREG(info.st_mode):
                raise ValueError('frontend dist contains a non-regular entry')
            total += info.st_size
            files.append((relative, file))
            if len(files) > 25000 or total > 1024 ** 3:
                raise ValueError('frontend dist exceeds size budget')
    for relative, file in sorted(files):
        h = hashlib.sha256()
        with file.open('rb') as stream:
            if relative == 'index.html':
                data = stream.read(MAX_INDEX_BYTES + 1)
                if not re.search(br'<(?:!doctype\s+html|html[\s>])', data[:1024], re.I) or len(data) > MAX_INDEX_BYTES:
                    raise ValueError('frontend dist index.html is not a valid-sized HTML file')
                h.update(data)
                index_hash = h.hexdigest()
            else:
                for chunk in iter(lambda: stream.read(1024 * 1024), b''):
                    h.update(chunk)
        digest.update(relative.encode('utf-8') + b'\0' + h.digest())
        js_count += relative.endswith(('.js', '.mjs')) and relative != '_app.config.js'
    if not index_hash or not js_count:
        raise ValueError('frontend dist requires index.html and compiled JavaScript')
    return digest.hexdigest(), index_hash


def frontend_overlay(dist):
    return {'services': {'frontend': {'volumes': [
        {'type': 'bind', 'source': str(dist).replace('$', '$$'), 'target': HTML_ROOT,
         'read_only': True, 'bind': {'create_host_path': False}}
    ]}}}


def swap_arguments(compose, override):
    overlay = ['-f', str(override)] if override else []
    return compose + overlay + ['up', '-d', '--no-deps', '--no-build', '--pull', 'never',
                                '--force-recreate', 'frontend']


def command(args, timeout=30):
    p = subprocess.run(args, check=False, text=True, capture_output=True, timeout=timeout)
    if p.returncode:
        # Compose output can contain interpolated deployment secrets. Do not echo it.
        raise ValueError(f'{args[0]} command failed (exit {p.returncode}); inspect local Docker logs')
    return p.stdout.strip()


def local_docker(read=command):
    if os.environ.get('DOCKER_HOST'):
        raise ValueError('DOCKER_HOST override is not allowed for this workflow')
    context = read(['docker', 'context', 'show'])
    host = json.loads(read(['docker', 'context', 'inspect', context]))[0]['Endpoints']['docker']['Host']
    if not host.startswith('unix:///'):
        raise ValueError('only a local Unix-socket Docker context is allowed')
    return ['docker', '--context', context]


def inspect_frontend(docker, compose, stockdir, project, edge, read=command):
    ids = read(compose + ['ps', '-q', 'frontend']).splitlines()
    if len(ids) != 1 or not re.fullmatch('[a-f0-9]{12,64}', ids[0]):
        raise ValueError('an existing running isolated frontend is required')
    frontend, = json.loads(read(docker + ['inspect', ids[0]]))
    labels = frontend['Config']['Labels']
    expected = {'com.docker.compose.project': project, 'com.docker.compose.service': 'frontend',
                'com.docker.compose.project.working_dir': str(stockdir)}
    if not frontend['State']['Running'] or any(labels.get(k) != v for k, v in expected.items()):
        raise ValueError('live container labels or project directory do not match the requested target')
    ports = frontend['NetworkSettings']['Ports']
    published = [{'host_ip': binding['HostIp'], 'published': binding['HostPort'],
                  'protocol': target.split('/')[-1], 'target': target.split('/')[0]}
                 for target, bindings in ports.items() for binding in (bindings or [])]
    validate_compose_ports(published, edge)
    return frontend


def other_containers(compose, services, read=command):
    return {service: read(compose + ['ps', '-q', service]).splitlines()
            for service in sorted(services) if service != 'frontend'}


def install_snapshot(source, artifacts, tree_hash, index_hash):
    final = artifacts / tree_hash
    artifacts.mkdir(parents=True, exist_ok=True)
    if final.exists():
        if dist_manifest(final) != (tree_hash, index_hash):
            raise ValueError('existing artifact snapshot does not match its content address')
        return final
    with tempfile.TemporaryDirectory(prefix='.copy-', dir=artifacts) as staging:
        copy = Path(staging) / 'dist'
        shutil.copytree(source, copy, symlinks=True)
        if dist_manifest(copy) != (tree_hash, index_hash):
            raise ValueError('dist changed while staging; retry from a finished build')
        copy.rename(final)
        for file in final.rglob('*'):
            file.chmod(0o555 if file.is_dir() else 0o444)
        final.chmod(0o555)
    return final


class NoRedirect(HTTPRedirectHandler):
    def redirect_request(self, *_args, **_kwargs):
        return None


def frontend_root_mounts(container):
    return [mount for mount in container.get('Mounts', []) if mount.get('Destination') == HTML_ROOT]


def verify_actual_mount(container, expected):
    mounts = frontend_root_mounts(container)
    if expected is None:
        if mounts:
            raise ValueError('frontend still has a root override after rollback')
        return
    if (len(mounts) != 1 or mounts[0].get('Type') != 'bind' or mounts[0].get('RW')
            or mounts[0].get('Source') != str(expected)):
        raise ValueError('running frontend does not use the requested read-only snapshot')


def verify_http(edge, expected):
    opener = build_opener(ProxyHandler({}), NoRedirect())
    for _ in range(20):
        try:
            with opener.open(f'http://127.0.0.1:{edge}/index.html', timeout=2) as response:
                content = response.read(MAX_INDEX_BYTES + 1)
                if len(content) <= MAX_INDEX_BYTES and (expected is None or hashlib.sha256(content).hexdigest() == expected):
                    return
        except OSError:
            pass
        time.sleep(0.5)
    raise ValueError('new frontend did not serve the expected index on the local edge')


def validate_isolated_ports(services):
    for service in services.values():
        if service.get('network_mode') == 'host':
            raise ValueError('host-network services are not part of the isolated single-site stack')
        for port in service.get('ports', []):
            if port.get('host_ip') != '127.0.0.1' or str(port.get('published')) == '18080':
                raise ValueError('all published stack ports must be loopback-only and exclude 18080')


def run(args):
    validate_target(args.project_name, args.edge_port)
    stockdir = Path(__file__).resolve().parent
    stock = stockdir / 'compose.yml'
    env_file = args.env_file.resolve(strict=True)
    if not stock.is_file() or not env_file.is_file():
        raise ValueError('explicit environment file and stock compose.yml must exist')
    dist = args.dist.absolute() if args.dist is not None else None
    tree_hash, index_hash = dist_manifest(dist) if dist is not None else (None, None)
    project = args.project_name
    edge = args.edge_port
    state = (Path.home() / '.cache' / 'voglander-fast' / 'frontend' / project).resolve()
    artifacts = state / 'dist'
    docker = local_docker()
    compose = docker + ['compose', '--project-directory', str(stockdir), '--project-name',
                      project, '--env-file', str(env_file), '-f', str(stock)]
    config = json.loads(command(compose + ['config', '--format', 'json']))
    if config.get('name') != project:
        raise ValueError('resolved Compose project name mismatch')
    services = config['services']
    validate_isolated_ports(services)
    validate_compose_ports(services['frontend'].get('ports', []), edge)
    if any(item.get('target') == HTML_ROOT for item in services['frontend'].get('volumes', [])):
        raise ValueError('stock Compose already mounts the frontend root')
    live = inspect_frontend(docker, compose, stockdir, project, edge)
    current = frontend_root_mounts(live)
    if current and (len(current) != 1 or current[0].get('Type') != 'bind' or current[0].get('RW')
                    or Path(current[0].get('Source', '/')).parent != artifacts
                    or not re.fullmatch('[a-f0-9]{64}', Path(current[0].get('Source', '/')).name)):
        raise ValueError('frontend root is managed by another configuration')
    snapshot = artifacts / tree_hash if tree_hash else None
    override = state / ('compose-' + tree_hash + '.json') if tree_hash else None
    desired = str(snapshot) if snapshot else None
    if (current[0]['Source'] if current else None) == desired:
        verify_actual_mount(live, snapshot)
        verify_http(edge, index_hash)
        print(f'{project}: frontend already matches the requested artifact or stock image')
        return
    arguments = swap_arguments(compose, override)
    if not args.apply:
        print('DRY RUN; no bind directory, override or container was changed.')
        if index_hash:
            print('artifact sha256:', tree_hash, '| index sha256:', index_hash)
        print(shlex.join(arguments))
        return

    state.mkdir(parents=True, mode=0o700, exist_ok=True)
    with (state / '.swap.lock').open('a') as lock:
        try:
            fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
        except BlockingIOError as error:
            raise ValueError('another frontend swap is active for this project') from error
        return apply_swap(dist, project, edge, state, artifacts, snapshot, override, tree_hash,
                          index_hash, docker, compose, stockdir, services, live, arguments)


def apply_swap(dist, project, edge, state, artifacts, snapshot, override, tree_hash,
               index_hash, docker, compose, stockdir, services, live, arguments):
    before = other_containers(compose, services)
    if override:
        install_snapshot(dist, artifacts, tree_hash, index_hash)
        with tempfile.NamedTemporaryFile('w', dir=state, delete=False) as pending:
            json.dump(frontend_overlay(snapshot), pending)
        os.replace(pending.name, override)
        resolved = json.loads(command(compose + ['-f', str(override), 'config', '--format', 'json']))
        projected = resolved['services']
        if any(projected.get(key) != value for key, value in services.items() if key != 'frontend'):
            raise ValueError('frontend override unexpectedly changes another service')
        validate_compose_ports(projected['frontend'].get('ports', []), edge)
        mounts = [m for m in projected['frontend'].get('volumes', []) if m.get('target') == HTML_ROOT]
        if (len(mounts) != 1 or mounts[0].get('type') != 'bind' or mounts[0].get('source') != str(snapshot)
                or mounts[0].get('read_only') is not True or mounts[0].get('bind', {}).get('create_host_path', False)):
            raise ValueError('resolved frontend mount differs from the staged read-only snapshot')

    # Revalidate the same live instance immediately before acting on the project.
    if inspect_frontend(docker, compose, stockdir, project, edge)['Id'] != live['Id']:
        raise ValueError('the targeted frontend changed during preflight; retry after other work')
    print('Recreating frontend only:', project, 'edge 127.0.0.1:' + str(edge), flush=True)
    command(arguments, timeout=90)
    if other_containers(compose, services) != before:
        raise ValueError('a non-frontend container changed; inspect concurrent project work')
    after = inspect_frontend(docker, compose, stockdir, project, edge)
    if after['Id'] == live['Id']:
        raise ValueError('frontend was not replaced')
    verify_actual_mount(after, snapshot)
    verify_http(edge, index_hash)
    print('Frontend verified; non-frontend container IDs unchanged.')


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--project-name', required=True)
    parser.add_argument('--edge-port', type=int, required=True)
    parser.add_argument('--env-file', type=Path, required=True)
    mode = parser.add_mutually_exclusive_group(required=True)
    mode.add_argument('--dist', type=Path)
    mode.add_argument('--rollback', action='store_true')
    parser.add_argument('--apply', action='store_true', help='mutate the existing isolated frontend; default is dry-run')
    args = parser.parse_args()
    try:
        run(args)
    except (ValueError, OSError, KeyError, TypeError, subprocess.TimeoutExpired) as error:
        print(f'FAIL: {error}', file=sys.stderr)
        return 1
    return 0


if __name__ == '__main__':
    sys.exit(main())
