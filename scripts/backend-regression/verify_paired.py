#!/usr/bin/env python3
"""Validate private HTTP traces against the same unmodified Apifox export and Surefire results."""
import argparse
import json
import re
import subprocess
from collections import Counter, defaultdict
from pathlib import Path
from xml.etree import ElementTree

from verify_apifox import HERE, load_contract, read, require, sha

ROOT = HERE.parents[1]
PACKAGE = 'io.github.lunasaw.voglander.web.api.runtime'
SOURCE = ROOT / 'voglander-web/src/test/java' / PACKAGE.replace('.', '/')
LAYERS = {'ApifoxBusinessIT': 'application', 'ApifoxVisionIT': 'application',
          'ApifoxPluginComponentsIT': 'component', 'ApifoxPluginIT': 'startup'}
CONTROLLERS = {'taskPlanning': 'VisionPluginTasksController', 'eventRead': 'VisionPluginEventReadController',
               'evidenceRead': 'VisionClipEvidenceController'}


def request_index(contract):
    endpoints = {e['id']: e for e in contract['endpoints']}
    mocks = {m['id']: m for m in contract['mocks']}
    examples = {}
    for case in contract['requestCases']:
        identity = case['id']
        key = case['binding']
        require(identity not in examples and contract['bindings'].get(key) == case['mockId'],
                f'Mislinked or duplicate request case {identity}')
        mock = mocks[case['mockId']]
        endpoint = endpoints.get(case['endpointId'])
        require(endpoint and mock['apiDetailId'] == endpoint['id'] and
                endpoint['method'] == case['customHttpRequest']['method'], f'Endpoint mismatch for case {identity}')
        declared = [r['code'] for r in endpoint['responses'] if str(r['id']) == str(case['responseId'])]
        require(declared == [mock['response']['code']], f'Response mismatch for case {identity}')
        examples[identity] = case
    require(examples, 'Empty request selection')
    return examples


ACTIVE_METHODS = {
    'unknownAccount', 'invalidPassword', 'disabledAccount', 'logoutInvalidatesOnlyItsOwnRefreshChain',
    'roleLifecycle', 'anonymousRoleWriteDenied', 'memberRoleWriteDenied',
    'failedProtocolLabSaveLeavesOriginalValue', 'damagedOnvifSettingIsNotSilentlyReplaced',
    'labPlaybackRejectsConcurrentAndInactiveReaders', 'labClientRegisterAndAdvertiseChannels', 'labCommandAndTimeline',
}


def active_methods(raw):
    methods = raw.split(',')
    require(set(methods) <= ACTIVE_METHODS and len(set(methods)) == len(methods), 'Invalid or suspended method')
    return methods


def suite_results(xml, methods=None):
    suites = {}
    for class_name, layer in LAYERS.items():
        if methods and class_name != 'ApifoxBusinessIT':
            continue
        name = PACKAGE + '.' + class_name
        expected = re.findall(r'@Test\s+void\s+(\w+)\(', (SOURCE / (class_name + '.java')).read_text())
        if methods:
            require(set(methods) <= set(expected), 'Missing selected method')
            expected = methods
        report = xml / ('TEST-' + name + '.xml')
        suite = ElementTree.parse(report).getroot()
        cases = suite.findall('testcase')
        require(expected and sorted(t.get('name') for t in cases) == sorted(expected)
                and int(suite.get('tests')) == len(expected), f'Partial or duplicate suite {name}')
        for test in cases:
            method = test.get('name')
            require(test.get('classname') == name and method not in suites and test.find('skipped') is None,
                    f'Wrong or skipped test {method}')
            status = 'fail' if test.find('failure') is not None else 'error' if test.find('error') is not None else 'pass'
            result = dict(suite=class_name, layer=layer, outcome=status, surefireSha256=sha(report))
            if method in CONTROLLERS and status == 'error':
                cause = 'Cannot subclass final class '
                detail = test.find('error').text or ''
                if cause + 'io.github.lunasaw.voglander.web.api.vision.plugin.events.' + CONTROLLERS[method] in detail:
                    result['startupBlocker'] = cause + CONTROLLERS[method]
            suites[method] = result
    return suites


def collect(contract, digest, evidence, xml, methods=None):
    examples = request_index(contract)
    endpoints = {e['id']: e for e in contract['endpoints']}
    mocks = {m['id']: m for m in contract['mocks']}
    results = suite_results(xml, methods)
    require({p.stem for p in evidence.glob('*.json')} == set(results), 'Partial or stale evidence')
    linked, blocked, used = defaultdict(list), set(), set()
    for name, result in results.items():
        trace = evidence / (name + '.json')
        packet = read(trace)
        require(packet['contractSha256'] == digest and packet['case'] == name, f'Mixed provenance {name}')
        metrics, requests = packet['metrics'], packet['requests']
        result.update(traceSha256=sha(trace), requests=len(requests), differences=[])
        if result['layer'] == 'startup':
            require(not requests and metrics['routes'], 'Startup must not be counted as business HTTP evidence')
            for route in metrics['routes']:
                endpoint = endpoints[route['endpointId']]
                require(endpoint['path'].startswith('/api/v1/vision/plugins/tasks') and endpoint['path'] == route['path']
                        and endpoint['method'].upper() == route['method']
                        and contract['bindings'][route['key']] == route['mockId']
                        and mocks[route['mockId']]['apiDetailId'] == endpoint['id'], f'Wrong startup route {name}')
                if not route['registered'] or result['outcome'] != 'pass':
                    blocked.add(endpoint['id'])
        else:
            require(requests, f'No HTTP evidence {name}')
        for position, action in enumerate(requests, 1):
            binding = action['key']
            used.add(binding)
            mock = mocks[contract['bindings'][binding]]
            endpoint = endpoints[mock['apiDetailId']]
            require(mock['id'] == action['mockId'] and endpoint['id'] == action['endpointId'] and
                    endpoint['method'].upper() == action['method'] and endpoint['path'] == action['path'] and
                    mock['response']['code'] == action['expectedHttp'], f'Wrong request binding {name}/{position}')
            if 'expectedCode' in action:
                source = json.loads(mock['response']['bodyData'])
                require(source.get('code') == action['expectedCode'], f'Changed code expectation {name}/{position}')
            if (action.get('actualHttp') != action['expectedHttp'] or
                    'expectedCode' in action and action.get('actualCode') != action['expectedCode']):
                result['differences'].append({k: action[k] for k in
                    ('key', 'endpointId', 'expectedHttp', 'actualHttp', 'expectedCode', 'actualCode') if k in action})
                require(result['outcome'] != 'pass', f'Unreported response mismatch {name}/{position}')
            case_id = action.get('requestCaseId')
            if case_id is not None:
                case = examples[case_id]
                require(case['binding'] == binding and case['responseId'] == action.get('responseId') and
                        action.get('requestMatch') in ('exact', 'bound-identifiers', 'bound-time-window'),
                        f'Wrong candidate request reference {name}/{position}')
                auth = case['customHttpRequest']['auth']
                require(action['bearer'] == (auth['type'] == 'bearer'), f'Wrong auth for {case_id}')
                if action['bearer'] and auth['bearer']['token'] == '{{qaMemberToken}}':
                    require(action.get('actor') == 'member', f'Not the member for {case_id}')
                window = '?from=' in case['customHttpRequest']['path']
                require(window == (action['requestMatch'] == 'bound-time-window'), f'Wrong time window for {case_id}')
                if window:
                    require(action['windowSeconds'] == 900 and isinstance(action['clockShiftMs'], int),
                            f'Unverified clock shift for {case_id}')
                linked[case_id].append(dict(method=name, step=position, layer=result['layer'],
                                            outcome=result['outcome'], match=action['requestMatch'],
                                            check=action.get('check'), intermediate=action.get('check') == 'await-sampling'))
    missing = sorted(set(examples) - set(linked))
    tested = {layer: sum(any(t['layer'] == layer and t['outcome'] == 'pass' and not t['intermediate'] for t in values)
                         for values in linked.values()) for layer in ('application', 'component')}
    counts = Counter(test['outcome'] for test in results.values())
    # A controller-only success cannot supply application acceptance even if Spring starts in a later revision.
    application_missing = sorted(k for k in examples if not any(
        t['layer'] == 'application' and t['outcome'] == 'pass' and not t['intermediate'] for t in linked.get(k, [])))
    return dict(contractSha256=digest, version=contract['version'], cases=results, totals=dict(counts),
                passed=methods is None and counts['pass'] == len(results) and not application_missing,
                selection=methods, selectionPassed=bool(methods) and counts['pass'] == len(methods),
                requestCases=len(examples), verified=tested, matchedRequests=dict(linked), missing=missing,
                requiresApplication=application_missing, blockedEndpoints=sorted(blocked),
                untestedBindings=sorted(k for k in contract['bindings'] if k.startswith('pair:') and not k.startswith('pair:align:') and k not in used))


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--evidence', type=Path, required=True)
    parser.add_argument('--xml', type=Path, required=True)
    parser.add_argument('--output', type=Path, required=True)
    parser.add_argument('--methods', type=active_methods)
    args = parser.parse_args()
    contract, digest = load_contract()
    summary = collect(contract, digest, args.evidence, args.xml, args.methods)
    summary['commit'] = subprocess.check_output(['git', 'rev-parse', 'HEAD'], cwd=ROOT, text=True).strip()
    summary['dirty'] = bool(subprocess.check_output(['git', 'status', '--porcelain'], cwd=ROOT))
    with args.output.open('x', encoding='utf-8') as stream:
        json.dump(summary, stream, ensure_ascii=False, indent=2)
    print('tests', summary['totals'], 'request cases', summary['requestCases'], 'verified', summary['verified'],
          'missing', len(summary['missing']), 'blocked endpoints', len(summary['blockedEndpoints']))
    if not summary['selectionPassed' if args.methods else 'passed'] or summary['dirty']:
        raise SystemExit(1)


if __name__ == '__main__':
    main()
