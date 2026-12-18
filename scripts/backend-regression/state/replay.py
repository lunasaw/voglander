#!/usr/bin/env python3
"""Replay only named #287 state cases against disposable instances, preserving every original script."""
import argparse
import json
import os
import subprocess
import sys
import traceback
from pathlib import Path

from selection import HERE, plans, prepare, readbacks, require, select
from verify_apifox import load_contract, sha, unselected_supplements
from build import build, revision, verify_candidate, SIMULATOR_SHA
from fixtures import SUITE, docker, fixture
from checks import Observer


def save(path, value):
    path.write_text(json.dumps(value, ensure_ascii=False, indent=2) + '\n')


def validate(steps, report, evidence):
    expected = [s['name'] for s in steps]
    observed = [s['name'] for s in steps if s['observe']]
    require(observed and observed == list(evidence), 'Missing or reordered observations')
    count = len(expected)
    total = sum(s['tests'] for s in steps)
    require(len(set(expected)) == count == len(report['executions']) == report['expected'] ==
            report['actual'] == report['requestCount'], 'Missing, duplicate or extra requests')
    require(report['passed'] is True and report['orderVerified'] is True and report['assertionsVerified'] is True
            and report['failures'] == 0 and report['expectedAssertions'] == report['assertions'] == total,
            'Newman failed or inconsistent totals')
    for step, execution in zip(steps, report['executions']):
        name = step['name']
        require(name == execution['expectedRef'] == execution['observedRef'] and
                name == f"{execution['scenario']}/{execution['ref']}" and
                all(step[k] == execution[k] for k in ('scenario', 'position', 'requestId', 'fingerprint', 'tests')),
                'Unexpected request or step identity')
        require(execution['ordered'] is True and execution['requestError'] is False and execution['skipped'] is False
                and type(execution['status']) is int and 100 <= execution['status'] < 600
                and execution['failed'] == [] and execution['assertions'] == step['tests'], 'Incomplete execution')
        if step['observe']:
            result = evidence[name]
            require(result.get('pass') is True and result.get('check'), 'State check failed')
            if (step['scenario'], step['position']) == (9147888, 4):
                require((result.get('logout') or {}).get('pass') is True, 'Missing logout check')


def run_batch(key, steps, reads, folder):
    folder.mkdir()
    selected = folder / 'selection.json'
    save(selected, dict(steps=steps, reads=reads))
    digest = sha(selected)
    observations = {}
    report = None
    with fixture(key, folder) as (name, env):
        observer = Observer(key, name)
        command = ['docker', 'run', '--pull=never', '--rm', '-i', '--name', name + '-runner',
                   '--network', 'container:' + name, '-v', f'{SUITE}:/suite:ro',
                   '-v', f'{selected}:/selection.json:ro', '-v', env['VGL_NEWMAN'] + ':/node_modules:ro',
                   '-e', 'NODE_PATH=/node_modules', '-e', 'qaPassword', '-e', 'qaCameraPassword',
                   '-e', 'mapSecA', '-e', 'mapSecB', '-e', 'mapRoute']
        if key == 'onvif':
            command.extend(['-v', name + '-recording:/camera-only:ro'])
        command.extend([env['VGL_NODE'], 'node', '/suite/state/execute.cjs'])
        wanted = iter(s for s in steps if s['observe'] or (s['scenario'], s['position']) == (9147888, 6))
        current = None
        with subprocess.Popen(command, env=env, stdin=subprocess.PIPE, stdout=subprocess.PIPE, text=True) as proc:
            for line in proc.stdout:
                message = json.loads(line)
                event = message['phase']
                if event == 'done':
                    require(report is None and not current and next(wanted, None) is None, 'Incomplete observations')
                    report = message['report']
                    save(folder / 'newman.json', report)
                    continue
                require(report is None, 'Unexpected event after completion')
                ref = message['name']
                if event == 'beforeRequest':
                    require(not current, 'Unpaired observation')
                    current = next(wanted)
                    require(ref == current['name'], 'Unexpected observation')
                    before = observer.snapshot(current)
                    if current['scenario'] == 9147859 and current['position'] >= 9:
                        before['runtime'] = message['facts']['runtime']
                else:
                    require(event == 'request' and current and ref == current['name'], 'Out of order response')
                    result = observer.verify(current, before, message['facts'])
                    if current['observe']:
                        observations[ref] = result
                    else:
                        refresh = observations['9147888/vgl-4']
                        refresh['logout'] = result
                        refresh['pass'] &= result['pass']
                    if not result['pass']:
                        print('State mismatch', ref, result.get('reason'), flush=True)
                    save(folder / 'state.json', observations)
                    current = None
                proc.stdin.write('+')
                proc.stdin.flush()
        require(sha(selected) == digest and report is not None, 'Missing or mismatched execution')
        validate(steps, report, observations)
        require(proc.returncode == 0, 'Runner returned an error')


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--out', required=True, type=Path)
    parser.add_argument('--select', required=True, nargs='+', help='Scenario IDs or ' + ', '.join(plans))
    args = parser.parse_args()
    os.umask(0o077)
    require(not sys.flags.optimize, 'Python assertions required')
    chosen = select(args.select)
    source = revision()
    contract, digest = load_contract()
    batches = prepare(chosen, contract)
    reads = readbacks(contract)
    supplements = unselected_supplements(contract)
    out = args.out.resolve()
    require(not out.is_relative_to(SUITE.parents[1]) and ':' not in str(out), 'Keep results outside checkout')
    modules = Path(os.environ['VGL_NEWMAN']).resolve(strict=True)
    require(json.loads((modules / 'newman/package.json').read_bytes())['version'] == '6.2.3' and
            ':' not in str(modules), 'Use Newman 6.2.3')
    os.environ['VGL_NEWMAN'] = str(modules)
    images = ['VGL_NODE']
    if {'onvif', 'cloud'} & batches.keys():
        images.append('VGL_RUNTIME')
    for image in images:
        os.environ[image] = docker('image', 'inspect', '--format', '{{.Id}}', '--', os.environ[image]).decode().strip()
    if 'onvif' in batches:
        actual = docker('run', '--pull=never', '--network', 'none', '--rm', '--entrypoint', 'sh',
                        os.environ['VGL_RUNTIME'], '-ec',
                        'test "$(id -u)" = 10001 && sha256sum /opt/voglander/onvif-server.jar')
        require(actual.split()[0].decode() == SIMULATOR_SHA, 'ONVIF runtime mismatch')
    out.mkdir(exist_ok=False)
    print('Building isolated candidate', source['commit'], flush=True)
    jar, receipt = build(out, source)
    os.environ.update(VGL_JAR=str(jar), VGL_SHA=receipt['jar'])
    save(out / 'build.json', receipt)
    metadata = dict(**receipt, input=digest, version=contract['version'], selected=sorted(chosen),
                    unselectedSupplements=supplements, node=os.environ['VGL_NODE'],
                    runtime=os.environ['VGL_RUNTIME'] if 'VGL_RUNTIME' in images else None,
                    batches={}, passed=False)
    save(out / 'summary.json', metadata)
    for key, steps in batches.items():
        verify_candidate(jar, receipt)
        counts = dict(requests=len(steps), assertions=sum(s['tests'] for s in steps),
                      observations=sum(s['observe'] for s in steps))
        print(key, counts, flush=True)
        folder = out / key
        try:
            run_batch(key, steps, reads, folder)
            passed = True
        except Exception:
            traceback.print_exc()
            passed = False
        metadata['batches'][key] = dict(passed=passed, clean=(folder / 'clean').is_file(), expected=counts,
                                         hashes={p.name: sha(p) for p in folder.glob('*.json')})
        save(out / 'summary.json', metadata)
    verify_candidate(jar, receipt)
    require(load_contract()[1] == digest and json.loads((out / 'build.json').read_bytes()) == receipt,
            'Mixed build or input')
    for key, batch in metadata['batches'].items():
        folder = out / key
        require(batch['hashes'] == {p.name: sha(p) for p in folder.glob('*.json')}, 'Evidence changed')
    metadata['passed'] = all(b['passed'] and b['clean'] for b in metadata['batches'].values())
    save(out / 'summary.json', metadata)
    return 0 if metadata['passed'] else 1


if __name__ == '__main__':
    sys.exit(main())
