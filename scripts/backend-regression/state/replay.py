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
from verify_apifox import load_contract, sha
from fixtures import SUITE, docker, fixture
from checks import Observer


def save(path, value):
    path.write_text(json.dumps(value, ensure_ascii=False, indent=2) + '\n')


def validate(steps, report, evidence):
    expected = [s['name'] for s in steps]
    observed = [s['name'] for s in steps if s['observe']]
    require(observed and observed == list(evidence), 'Missing or reordered observations')
    require(expected == [e['observedRef'] for e in report['executions']], 'Missing or reordered requests')
    require(report['passed'] and report['assertions'] == sum(s['tests'] for s in steps), 'Newman failed')
    for step, execution in zip(steps, report['executions']):
        require(execution['ordered'] and not execution['requestError'] and not execution['skipped']
                and not execution['failed'] and execution['assertions'] == step['tests'], 'Incomplete execution')
    require(all(s['pass'] for s in evidence.values()), 'State check failed')


def run_batch(key, steps, folder):
    folder.mkdir()
    selected = folder / 'selection.json'
    save(selected, dict(steps=steps, reads=readbacks()))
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
    chosen = select(args.select)
    batches = prepare(chosen)
    _, digest = load_contract()
    require(not sys.flags.optimize, 'Python assertions required')
    out = args.out.resolve()
    require(not out.is_relative_to(SUITE.parents[1]) and ':' not in str(out), 'Keep results outside checkout')
    jar = Path(os.environ['VGL_JAR']).resolve(strict=True)
    require(sha(jar) == os.environ['VGL_SHA'] and ':' not in str(jar), 'Candidate mismatch')
    os.environ['VGL_JAR'] = str(jar)
    modules = Path(os.environ['VGL_NEWMAN']).resolve(strict=True)
    require(json.loads((modules / 'newman/package.json').read_bytes())['version'] == '6.2.3' and
            ':' not in str(modules), 'Use Newman 6.2.3')
    os.environ['VGL_NEWMAN'] = str(modules)
    for image in ['VGL_NODE', 'VGL_RUNTIME']:
        if image == 'VGL_NODE' or {'onvif', 'cloud'} & batches.keys():
            os.environ[image] = docker('image', 'inspect', '--format', '{{.Id}}', '--', os.environ[image]).decode().strip()
    out.mkdir(exist_ok=False)
    revision = subprocess.check_output(['git', 'rev-parse', 'HEAD'], cwd=SUITE, text=True).strip()
    dirty = bool(subprocess.check_output(['git', 'status', '--porcelain'], cwd=SUITE))
    metadata = dict(commit=revision, dirty=dirty, input=digest, jar=sha(jar), selected=sorted(chosen),
                    node=os.environ['VGL_NODE'], runtime=os.getenv('VGL_RUNTIME'), batches={}, passed=False)
    save(out / 'summary.json', metadata)
    for key, steps in batches.items():
        print(key, 'requests', len(steps), 'state checks', sum(s['observe'] for s in steps), flush=True)
        folder = out / key
        try:
            run_batch(key, steps, folder)
            passed = True
        except Exception:
            traceback.print_exc()
            passed = False
        metadata['batches'][key] = dict(passed=passed, clean=(folder / 'clean').is_file(),
            hashes={p.name: sha(p) for p in folder.glob('*.json')})
        save(out / 'summary.json', metadata)
    require(sha(jar) == metadata['jar'] and load_contract()[1] == digest and
            subprocess.check_output(['git', 'rev-parse', 'HEAD'], cwd=SUITE, text=True).strip() == revision and
            (dirty or not subprocess.check_output(['git', 'status', '--porcelain'], cwd=SUITE)), 'Mixed inputs')
    metadata['passed'] = all(b['passed'] and b['clean'] for b in metadata['batches'].values())
    save(out / 'summary.json', metadata)
    return 0 if metadata['passed'] else 1


if __name__ == '__main__':
    sys.exit(main())
