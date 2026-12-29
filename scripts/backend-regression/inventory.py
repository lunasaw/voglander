"""Fail on route drift even when additions and removals cancel in the total."""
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


def reviewed_inventory():
    inventory = json.loads((HERE / 'runtime.json').read_bytes())
    inputs = json.loads((ROOT / 'voglander-web/src/test/resources/runtime-routes-v1.json').read_bytes())
    expected = inventory['routes']
    if len(expected) != 444 or len(inputs['routes']) != 33 or not inputs['routes'].keys() <= expected.keys():
        raise ValueError('Review the changed route and scenario inventory together')
    return inventory, inputs


def main():
    inventory, inputs = reviewed_inventory()
    expected = inventory['routes']
    report = json.loads((ROOT / 'voglander-web/target/runtime-routes-v1.json').read_bytes())
    observed = {(s['route'], s['http']) for s in report['requests']}
    if (report['version'] != inputs['version'] or report['routes'] != inputs['routes']
            or not set(inputs['routes'].items()) <= observed):
        raise ValueError('Missing runtime route HTTP evidence')
    counts = {}
    for name in ('backend', 'default-backend'):
        actual = capture(inventory[name], Path(os.environ['VGL_JAR']))
        wanted = {key for key, roles in expected.items() if name in roles}
        if actual != wanted:
            raise ValueError(f'{name} missing {sorted(wanted-actual)}, unexpected {sorted(actual-wanted)}')
        counts[name] = len(actual)
    counts['distinct'] = len(expected)
    print('Registered routes', counts)
    Path(sys.argv[1]).write_text(json.dumps(counts) + '\n')


if __name__ == '__main__':
    main()
