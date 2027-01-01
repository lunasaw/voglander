"""Fail on route drift even when additions and removals cancel in the total."""
import hashlib
import json
import os
from pathlib import Path
import re
import secrets
import subprocess
import sys
import time

HERE = Path(__file__).resolve().parent
ROOT = HERE.parents[1]
PROFILES = ('backend', 'default-backend')

# Reviewed independently of the application change. Each digest pins all flags, routes and roles.
REVIEWED = {
    '41bca03bc2dce66ca81d58fd23aac700b6a2d70773978d0a17b8a5ab5e299469':
        {'distinct': 444, 'backend': 442, 'default-backend': 401},
    '78d7c4bf7e5b8ea5332b8810adc38ec7ca40268a1f292901ecdd1e88f7e6a332':
        {'distinct': 452, 'backend': 450, 'default-backend': 409},
}


def docker(*args, env=None):
    return subprocess.check_output(['docker', *args], env=env, text=True,
                                   stderr=subprocess.STDOUT, timeout=45).strip()


def mappings(log):
    total = re.search(r"(\d+) mappings in 'requestMappingHandlerMapping'", log)
    if not total:
        return None
    rows = [line for line in log.splitlines() if line.startswith('\t{')]
    if len(rows) != int(total[1]):
        return None
    result = set()
    for row in rows:
        match = re.fullmatch(r'\t\{(\w*) \[([^\]]+)\].*?\}: .*', row)
        if not match:
            raise ValueError('Unknown Spring handler mapping format')
        for path in match[2].split(' || '):
            if not re.match(r'^/(error$|swagger-ui|v3/api-docs)', path):
                result.add((match[1] or 'ANY') + ' ' + path)
    return result


def capture(flags, jar):
    # No host ports, existing volume or site credentials. Redis owns the isolated network.
    env = dict(flags, VOG_MEDIA_IP='127.0.0.1', VOG_ADMIN_PASSWORD=secrets.token_hex(16),
               VOG_JWT_SECRET=secrets.token_hex(32), VOG_ZLM_SECRET=secrets.token_hex(24),
               VOGLANDER_TIANYAN_ACTORIDS='1', VOG_JAR_PATH='/candidate.jar',
               LOGGING_CONFIG='file:/trace.xml', JAVA_TOOL_OPTIONS='-XX:TieredStopAtLevel=1 -Xmx640m -XX:ActiveProcessorCount=2')
    owner = docker('run', '-d', '--pull=never', '--network=none', '--tmpfs', '/data:size=32m',
                   'redis:7.2.11-alpine', 'redis-server', '--port', '16379', '--save', '')
    try:
        cmd = ['run', '-d', '--pull=never', '--network=container:' + owner,
               '--tmpfs', '/data:size=128m', '--tmpfs', '/recordings:size=32m', '-w', '/data',
               '-v', f'{jar}:/candidate.jar:ro', '-v', f'{ROOT}/deploy/single-site/start.sh:/start.sh:ro',
               '-v', f'{HERE}/runner/kits/core/trace.xml:/trace.xml:ro']
        for key in env:
            cmd.extend(['-e', key])
        app = docker(*cmd, 'maven:3.9.11-eclipse-temurin-17', 'bash', '/start.sh', env={**os.environ, **env})
        try:
            for _ in range(120):
                routes = mappings(docker('logs', app))
                if routes:
                    return routes
                if docker('inspect', '-f', '{{.State.Running}}', app) != 'true':
                    break
                time.sleep(1)
            raise RuntimeError('Incomplete Spring registration log')
        finally:
            docker('rm', '-fv', app)
    finally:
        docker('rm', '-fv', owner)


def unique_keys(pairs):
    result = dict(pairs)
    if len(result) != len(pairs):
        raise ValueError('Duplicate route inventory key')
    return result


def reviewed_counts(inventory):
    routes = inventory.get('routes') if isinstance(inventory, dict) else None
    if not isinstance(routes, dict):
        raise ValueError('Invalid route inventory')
    for roles in routes.values():
        if not isinstance(roles, list) or not all(role in PROFILES for role in roles):
            raise ValueError('Invalid route profiles')
    normalized = {**inventory, 'routes': {key: sorted(roles) for key, roles in routes.items()}}
    data = json.dumps(normalized, sort_keys=True, separators=(',', ':')).encode()
    approved = REVIEWED.get(hashlib.sha256(data).hexdigest())
    counts = {name: sum(name in roles for roles in routes.values()) for name in PROFILES}
    counts['distinct'] = len(routes)
    if counts != approved:
        raise ValueError('Review the complete route inventory and profile flags')
    return approved.copy()


def reviewed_inventory():
    inventory = json.loads((HERE / 'runtime.json').read_bytes(), object_pairs_hook=unique_keys)
    reviewed_counts(inventory)
    probes = ROOT / 'voglander-web/src/test/resources/runtime-routes-v1.json'
    inputs = json.loads(probes.read_bytes(), object_pairs_hook=unique_keys)
    if len(inputs['routes']) != 33 or not inputs['routes'].keys() <= inventory['routes'].keys():
        raise ValueError('Review the changed route and scenario inventory together')
    return inventory, inputs


def registered_counts(inventory, jar):
    expected = inventory['routes']
    counts = {}
    for name in PROFILES:
        actual = capture(inventory[name], jar)
        wanted = {key for key, roles in expected.items() if name in roles}
        if actual != wanted:
            raise ValueError(f'{name} missing {sorted(wanted-actual)}, unexpected {sorted(actual-wanted)}')
        counts[name] = len(actual)
    counts['distinct'] = len(expected)
    return counts


def main():
    inventory, inputs = reviewed_inventory()
    report = json.loads((ROOT / 'voglander-web/target/runtime-routes-v1.json').read_bytes())
    observed = {(s['route'], s['http']) for s in report['requests']}
    if (report['version'] != inputs['version'] or report['routes'] != inputs['routes']
            or not set(inputs['routes'].items()) <= observed):
        raise ValueError('Missing runtime route HTTP evidence')
    counts = registered_counts(inventory, Path(os.environ['VGL_JAR']))
    print('Registered routes', counts)
    Path(sys.argv[1]).write_text(json.dumps(counts) + '\n')


if __name__ == '__main__':
    main()
