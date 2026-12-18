#!/usr/bin/env python3
"""Bind a private #287 Java run to its candidate, selected HTTP steps, v4 input and Surefire results."""
import argparse
import base64
import json
import os
import re
import secrets
import subprocess
from pathlib import Path
from typing import NamedTuple, Optional
from xml.etree import ElementTree

from verify_apifox import HERE, load_contract, read, require, sha

ROOT = HERE.parents[1]
SUITE = 'io.github.lunasaw.voglander.web.api.runtime.ApifoxContractTest$BusinessTest'


class Step(NamedTuple):
    key: str
    check: str = 'envelope'
    example: Optional[int] = None


def role_steps():
    def role(key, check='envelope', example=None):
        return Step('pair:role:' + key, check, example)

    def page(key, example):
        return role(key, 'synthetic-role-projection', example)

    steps = [role('menus', example=441341794), page('empty', 441341786), role('empty'),
             role('created', 'exact'), role('list'), role('list'), role('detail'), page('list', 441341787),
             role('invalid', 'exact'), role('list'), role('detail')]
    for state, detail, example in [('disabled', 'afterDisable', 441341788), ('list', 'detail', 441341787),
                                   ('renamed', 'afterRename', 441341789), ('added', 'afterAdd', 441341790),
                                   ('replaced', 'afterReplace', 441341791), ('cleared', 'afterClear', 441341792)]:
        steps.extend([role('updated', 'exact'), role(state), role(detail), page(state, example)])
    return steps + [role('updated', 'exact', 441341796), role('emptyRenamed'), page('emptyRenamed', 441341793),
                    role('deleted', 'exact'), role('empty'), role('missing', 'exact'), page('empty', 441341786)]


# Both credentials are generated in the isolated SQLite database. Only canonical requests earn example credit.
LOGIN = [Step('preview:468952853')] * 2
LAB = Step('page:BusinessSettings:labOn')
ONVIF = Step('component:OnvifNetworkSettings:defaults', 'exact')
INACTIVE = Step('pair:gb:noPlayback', 'exact', 441341354)
PLANS = {
    'roleLifecycle': LOGIN + role_steps(),
    'failedProtocolLabSaveLeavesOriginalValue': LOGIN + [LAB, Step('page:BusinessSettings:labFailure', 'exact'), LAB],
    'damagedOnvifSettingIsNotSilentlyReplaced': LOGIN + [
        ONVIF, Step('component:OnvifNetworkSettings:readFailed', 'exact'), ONVIF],
    'labPlaybackRejectsConcurrentAndInactiveReaders': LOGIN + [
        INACTIVE, Step('preview:547579764', 'exact', 441341721), Step('sample:547581539', 'exact-bytes'),
        Step('pair:gb:busy', 'exact', 441341723), Step('preview:547579764', 'exact', 441341722), INACTIVE],
}


def active_methods(raw):
    methods = list(PLANS) if raw is None else raw.split(',')
    require(set(methods) <= PLANS.keys() and len(set(methods)) == len(methods), 'Invalid or duplicate method')
    return methods


def candidate(digest, methods):
    def git(*args):
        return subprocess.check_output(['git', *args], cwd=ROOT, text=True).strip()

    require(not git('status', '--porcelain'), 'Use a clean checkout')
    commit, tree = git('rev-parse', 'HEAD', 'HEAD^{tree}').splitlines()
    return dict(commit=commit, tree=tree, contractSha256=digest, selection=methods)


def regular(path):
    require(path.is_file() and not path.is_symlink(), f'Missing or linked file {path.name}')
    return path


def check_identity(run, expected):
    path = regular(run / 'identity.json')
    saved = read(path)
    nonce = saved.pop('nonce', '')
    require(saved == expected and re.fullmatch('[0-9a-f]{32}', nonce), 'Wrong candidate, input or selection')
    require(regular(run / 'maven.exit').read_text().strip() == '0', 'Maven did not succeed')
    return sha(path)


def check_container(run, run_id, image):
    isolation, cleanup = regular(run / 'isolation'), regular(run / 'cleanup')
    fields = isolation.read_text().split()
    require(len(fields) == 4 and re.fullmatch('[0-9a-f]{64}', fields[0])
            and fields[1:] == [image, 'none', run_id], 'Wrong container, image, network or run identity')
    require(cleanup.read_text() == fields[0] + ' removed\n', 'Maven container removal not confirmed')
    return dict(isolationSha256=sha(isolation), cleanupSha256=sha(cleanup))


def suite_results(directory, methods, run_id):
    report = regular(directory / ('TEST-' + SUITE + '.xml'))
    require(not directory.is_symlink() and list(directory.glob('*.xml')) == [report], 'Unexpected Surefire XML')
    suite = ElementTree.parse(report).getroot()
    require(suite.tag == 'testsuite' and suite.get('name') == SUITE and suite.get('tests') == str(len(methods))
            and all(suite.get(k) == '0' for k in ('errors', 'failures', 'skipped')), 'Invalid Surefire totals')
    stamps = suite.findall("./properties/property[@name='voglander.paired.run']")
    require([p.get('value') for p in stamps] == [run_id], 'Stale Surefire XML')
    cases = suite.findall('testcase')
    require(sorted(t.get('name', '') for t in cases) == sorted(methods), 'Partial, extra or duplicate test')
    for case in cases:
        require(case.get('classname') == SUITE and not any(case.find(k) is not None for k in
                ('failure', 'error', 'skipped', 'flakyFailure', 'flakyError', 'rerunFailure', 'rerunError')),
                'Unexpected, skipped or failed test')
    return sha(report)


def check_steps(name, requests):
    actual = [Step(r.get('key'), r.get('check'), r.get('requestCaseId')) for r in requests]
    require(actual == PLANS[name], f'Wrong steps, checks or request examples for {name}')


def expectations(contract, methods):
    require(contract['version'] == 'vog-paired-287-v4', 'Expected the reviewed v4 freeze')
    endpoints = {e['id']: e for e in contract['endpoints']}
    mocks = {m['id']: m for m in contract['mocks']}
    examples = {e['id']: e for e in contract['requestCases']}
    require(len(endpoints) == len(contract['endpoints']) and len(mocks) == len(contract['mocks']) and
            len(examples) == len(contract['requestCases']), 'Duplicate contract IDs')
    expected = {}
    for step in {s for method in methods for s in PLANS[method]}:
        mock = mocks[contract['bindings'][step.key]]
        endpoint = endpoints[mock['apiDetailId']]
        response = mock['response']
        fields = dict(mockId=mock['id'], endpointId=endpoint['id'], path=endpoint['path'],
                      method=endpoint['method'].upper(), bearer=step not in LOGIN,
                      expectedHttp=response['code'], actualHttp=response['code'])
        if step.check == 'exact-bytes':
            fields.update(contentType='video/x-flv', byteCount=len(base64.b64decode(response['bodyData'], validate=True)))
        else:
            body = json.loads(response['bodyData'])
            fields.update(expectedCode=body['code'], actualCode=body['code'])
            if step.check == 'synthetic-role-projection':
                fields.update(expectedSyntheticRows=len(body['data']['items']), totalPresent=True)
        if response['code'] >= 400:
            fields.update(noStore=True)
        if step.example is not None:
            example = examples[step.example]
            request = example['customHttpRequest']
            codes = [r['code'] for r in endpoint['responses'] if str(r['id']) == str(example['responseId'])]
            require(example['binding'] == step.key and example['mockId'] == mock['id']
                    and example['endpointId'] == endpoint['id'] and request['method'] == endpoint['method']
                    and request['auth']['type'] == 'bearer' and request['auth']['bearer']['token'] == '{{qaToken}}'
                    and codes == [response['code']], f'Mislinked request example {step.example}')
            fields.update(responseId=example['responseId'], actor='principal')
        expected[step] = fields
    return expected


def collect(run, identity, version, expected):
    methods = identity['selection']
    run_id = check_identity(run, identity)
    receipts = check_container(run, run_id, identity['mavenImage'])
    xml_sha = suite_results(run / 'xml', methods, run_id)
    traces = run / 'traces'
    require(not traces.is_symlink() and {p.stem for p in traces.glob('*.json')} == set(methods),
            'Partial or stale traces')
    cases = {}
    for name in methods:
        trace = regular(traces / (name + '.json'))
        packet = read(trace)
        require(packet.get('runId') == run_id and packet['contractSha256'] == identity['contractSha256']
                and packet['case'] == name, f'Mixed provenance {name}')
        requests = packet['requests']
        check_steps(name, requests)
        for position, (row, step) in enumerate(zip(requests, PLANS[name]), 1):
            require(all(row.get(k) == v for k, v in expected[step].items()), f'Wrong HTTP result {name}/{position}')
            if step.example is not None:
                matches = ('exact', 'bound-identifiers') if step.key == 'pair:role:updated' else ('exact',)
                require(row.get('requestMatch') in matches, f'Wrong request match {name}/{position}')
        ids = sorted({s.example for s in PLANS[name] if s.example is not None})
        cases[name] = dict(traceSha256=sha(trace), requests=len(requests), requestCases=ids)
    examples = {key for case in cases.values() for key in case['requestCases']}
    return dict(**identity, **receipts, runId=run_id, version=version, surefireSha256=xml_sha,
                mavenExitSha256=sha(run / 'maven.exit'), mavenLogSha256=sha(regular(run / 'maven.log')),
                cases=cases, totals=dict(tests=len(cases), passed=len(cases), failures=0, errors=0, skipped=0),
                requests=sum(c['requests'] for c in cases.values()), requestCases=len(examples),
                selectionPassed=True, passed=set(methods) == PLANS.keys())


def save(path, data):
    with path.open('x', encoding='utf-8') as stream:
        json.dump(data, stream, ensure_ascii=False, indent=2)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('run', type=Path)
    mode = parser.add_mutually_exclusive_group()
    mode.add_argument('--prepare', metavar='IMAGE_ID', help='Freeze the candidate and local Maven image ID')
    mode.add_argument('--finish', action='store_true', help='Check this run and create its summary once')
    args = parser.parse_args()
    run = args.run
    require(run.is_dir() and not run.is_symlink() and ROOT not in (run.resolve(), *run.resolve().parents),
            'Use a private directory outside the repository')
    methods = active_methods(os.environ.get('VOG_PAIRED_METHODS'))
    contract, digest = load_contract()
    identity = candidate(digest, methods)
    expected = expectations(contract, methods)
    path = run / 'identity.json'
    image = args.prepare if args.prepare is not None else read(regular(path)).get('mavenImage', '')
    require(re.fullmatch('sha256:[0-9a-f]{64}', image), 'Expected the full Maven image ID')
    identity['mavenImage'] = image
    if args.prepare:
        require(not any(run.iterdir()), 'Run directory is not empty')
        save(path, dict(**identity, nonce=secrets.token_hex(16)))
        print(identity['commit'], sha(path), SUITE + '#' + '+'.join(methods))
        return
    summary = collect(run, identity, contract['version'], expected)
    path = run / 'summary.json'
    if args.finish:
        save(path, summary)
    else:
        require(read(regular(path)) == summary, 'Evidence changed after the run')
    print('tests', summary['totals'], 'requests', summary['requests'], 'unique examples', summary['requestCases'])


if __name__ == '__main__':
    main()
