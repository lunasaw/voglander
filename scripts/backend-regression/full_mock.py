"""Run only reviewed, in-process Mock tests. No environment preparation or fallback."""
import argparse
import json
import os
from pathlib import Path
import re
import subprocess
import sys
import time

from verify_apifox import V4_SHA256, sha

HERE = Path(__file__).resolve().parent
ROOT = HERE.parent.parent
PLAN = HERE / 'full-mock-287.json'
REPORTS = ROOT / 'voglander-web/target/surefire-reports'
SELECTOR = re.compile(r'io\.github\.lunasaw\.voglander\.(?:\w+\.)+\w+Tests?(?:\$\w+IT)?#\w+'
                      r'|io\.github\.lunasaw\.voglander\.web\.config\.(?:ExternalApi|Proxy)MockContractIT#\w+', re.ASCII)


def require(ok, message):
    if not ok:
        raise ValueError(message)


def unique(pairs):
    require(len(dict(pairs)) == len(pairs), 'duplicate in selection')
    return dict(pairs)


def read_plan():
    plan = json.loads(PLAN.read_bytes(), object_pairs_hook=unique)
    require(plan['contract'] == 'vog-paired-287-v4' and plan['sha256'] == V4_SHA256, 'unexpected source')
    for file, digest in plan['projections'].items():
        require(re.fullmatch(r'[\w-]+-287.json', file) and sha(HERE / file) == digest, 'projection drift: ' + file)
    tests = dict(plan['tests'])
    supplemental = plan['supplemental']
    require(tests and supplemental and tests.keys().isdisjoint(supplemental), 'empty or overlapping sets')
    tests.update(supplemental)
    for method, count in tests.items():
        require(SELECTOR.fullmatch(method) and type(count) is int and count > 0, 'invalid selector: ' + method)
        require(not re.search(r'[.$](?:vision|tianyan)', method, re.I), 'deferred method')
        owner, name = method.split('#')
        source = ROOT / 'voglander-web/src/test/java' / (owner.split('$')[0].replace('.', '/') + '.java')
        require(source.is_file(), 'missing test class: ' + owner)
    return tests


def git(*args):
    return subprocess.check_output(['git', *args], text=True).strip()


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('evidence', type=Path, help='new private evidence directory outside the worktree')
    parser.add_argument('--settings', type=Path, help='offline Maven settings')
    parser.add_argument('--repository', type=Path, help='existing Maven local repository')
    args = parser.parse_args()
    output = args.evidence.resolve()
    settings = args.settings.resolve() if args.settings else None
    repository = args.repository.resolve() if args.repository else None
    os.chdir(ROOT)
    os.umask(0o077)
    tests = read_plan()
    require(not output.is_relative_to(ROOT) and not output.exists(), 'use a new private directory')
    require(not git('status', '--porcelain') and not REPORTS.exists() and not REPORTS.is_symlink(),
            'use a clean candidate and archive prior reports first')
    source = Path(os.environ['VOG_APIFOX_CONTRACT']).resolve()
    require(sha(source) == V4_SHA256, 'wrong export')
    env = dict(os.environ, VOG_APIFOX_CONTRACT=str(source), VOG_APIFOX_SHA256=V4_SHA256)
    subprocess.run(['node', '-e', "require('node:assert/strict').equal("
                    "require('postman-sandbox/package.json').version,'4.7.1')"], env=env, check=True)
    output.mkdir(parents=True, mode=0o700)
    record = output / 'record.json'
    data = dict(sha=git('rev-parse', 'HEAD'), startedNs=time.time_ns(), reports=str(REPORTS),
                tests=tests, source=V4_SHA256, selection=sha(PLAN))
    record.write_text(json.dumps(data, indent=2) + '\n')
    cmd = ['mvn', '-o', '-ntp', '-B']
    if settings:
        cmd.extend(['-gs', str(settings), '-s', str(settings)])
    if repository:
        cmd.append('-Dmaven.repo.local=' + str(repository))
    cmd.extend(['-pl', 'voglander-web', '-am', '-Djacoco.skip=true', '-Djava.io.tmpdir=/tmp',
                '-Dsurefire.failIfNoSpecifiedTests=false', '-Dtest=' + ','.join(tests), 'test'])
    with (output / 'maven.log').open('x') as log:
        run = subprocess.run(cmd, env=env, stdout=log, stderr=subprocess.STDOUT)
    gate = subprocess.run([sys.executable, '-B', 'scripts/governance/gate.py', 'reports', '--record', str(record)])
    require(sha(source) == V4_SHA256 and sha(PLAN) == data['selection'], 'input changed')
    require(run.returncode == gate.returncode == 0, 'incomplete or failing reports')
    print('Verified', len(tests), 'methods,', sum(tests.values()), 'instances including historical checks')


if __name__ == '__main__':
    main()
