#!/usr/bin/env python3
"""Cross-reference promoted Mock rules with measured sources. This is a comparison, never a page pass count."""
import argparse
from collections import Counter, defaultdict
from datetime import datetime, timezone
import json
from pathlib import Path
import re

from verify_apifox import baseline, compare, load_contract, read, require, sha
from verify_paired import request_index


def references(contract):
    mocks = {m['id']: m for m in contract['mocks']}
    bindings = contract['bindings']
    cases = {str(k): v for k, v in request_index(contract).items()}
    steps = {str(g['id']) + '/' + s['id']: s for g in contract['scenarioIndex'] for s in g['steps']}
    sources = contract['promotionSources']
    require(set(sources) == set(contract['promotions']), 'Unexplained rule mapping')
    result = {}
    for label, key in contract['promotions'].items():
        basis = str(sources[label]['basis'])
        mock = mocks[bindings[key]]
        endpoint = mock['apiDetailId']
        require(mocks[bindings[label]]['apiDetailId'] == endpoint, f'Changed endpoint for {label}')
        if basis in steps:
            kind = 'scenario'
            require(endpoint == steps[basis]['endpointId'], f'Wrong scenario source for {label}')
        elif basis in cases:
            kind = 'request'
            require(endpoint == cases[basis]['endpointId'] and mock['id'] == cases[basis]['mockId'],
                    f'Wrong request source for {label}')
        else:
            require(basis == 'requestCases', f'Unknown source for {label}')
            kind = 'binding'
        result[label] = dict(binding=key, mockId=mock['id'], endpointId=endpoint, basis=basis, kind=kind,
                             originalMockId=bindings[label], group=sources[label]['group'])
    return result


def check_variables(contract):
    mocks = {m['id']: m for m in contract['mocks']}
    names = set()
    for variable in contract.get('requestVariables', []):
        name = variable['name']
        require(name not in names, 'Duplicate variable name')
        names.add(name)
        value = json.loads(mocks[variable['mockId']]['response']['bodyData'])
        for item in variable['selector'].split('.'):
            m = re.fullmatch(r'(\w+)(?:\[(\d+)\])?', item)
            require(m, 'Invalid source selector')
            value = value[m[1]]
            if m[2] is not None:
                value = value[int(m[2])]
        conversion = variable['source'].partition(';')[2].strip()
        if conversion == 'String(ms)':
            value = str(value)
        elif conversion:
            shift = re.fullmatch(r'ISO8601\(([+-]?\d+)ms\)', conversion)
            require(shift, 'Unsupported source conversion')
            value = datetime.fromtimestamp((value + int(shift[1])) / 1000, timezone.utc)
            value = value.isoformat(timespec='milliseconds').replace('+00:00', 'Z')
        require(value == variable['value'], f'Source value changed for {name}')
    return len(names)


def response_shape(response):
    data = response['bodyData']
    if not data:
        return None, {'$': ['empty']}
    mime = next((h['value'] for h in response['headers'] if h['key'].lower() == 'content-type'), '')
    if 'json' not in mime:
        return None, {'$': ['non-json']}
    value = json.loads(data)
    fields = defaultdict(set)

    def visit(path, item, level=0):
        if level > 16:
            fields[path].add('nested')
            return
        kind = {dict: 'object', list: 'array', str: 'string', int: 'integer', float: 'number',
                bool: 'boolean', type(None): 'null'}[type(item)]
        if isinstance(item, float) and item.is_integer():
            kind = 'integer'
        fields[path].add(kind)
        if isinstance(item, dict):
            for k, v in item.items():
                key = k if (re.fullmatch(r'[A-Za-z_][A-Za-z0-9_-]{0,54}', k)
                            and not re.search(r'[0-9a-fA-F]{12}', k)) else '*'
                visit(path + '.' + key, v, level + 1)
        elif isinstance(item, list):
            for child in item:
                visit(path + '[]', child, level + 1)

    visit('$', value)
    return (value.get('code') if isinstance(value, dict) else None), {p: sorted(t) for p, t in fields.items()}


def differences(expected, observed):
    if not observed:
        return dict(available=False)
    actual = {p: sorted(t) for p, t in observed.items() if p.startswith('$')}
    mismatch = {p: dict(expected=expected[p], actual=actual[p])
                for p in sorted(expected.keys() & actual.keys()) if expected[p] != actual[p]}
    return dict(available=True, missing=sorted(expected.keys() - actual.keys()),
                additional=sorted(actual.keys() - expected.keys()), differentTypes=mismatch)


def supplemental(paired, directory):
    by_case, by_mock = defaultdict(list), defaultdict(list)
    for method, test in paired['cases'].items():
        path = directory / (method + '.json')
        require(path.parent == directory and sha(path) == test['traceSha256'], 'Stale or invalid trace')
        packet = read(path)
        require(packet['contractSha256'] == paired['contractSha256'], 'Mixed supplemental trace')
        for position, item in enumerate(packet['requests'], 1):
            case = item.get('requestCaseId')
            record = dict(layer=test['layer'], test=method, step=position, testOutcome=test['outcome'],
                          endpointId=item['endpointId'], requestCaseId=case, actualHttp=item.get('actualHttp'),
                          actualCode=item.get('actualCode'), observedShape=item.get('observedShape'),
                          requestEvidence=item.get('requestMatch', 'binding-only'), traceSha256=test['traceSha256'])
            record.update(check=item.get('check'), intermediate=item.get('check') == 'await-sampling')
            for key in ('windowSeconds', 'clockShiftMs', 'actualRows', 'expectedSyntheticRows', 'totalPresent'):
                if key in item:
                    record[key] = item[key]
            if case is not None:
                by_case[str(case)].append(record)
            by_mock[item['mockId']].append(record)
    return by_case, by_mock


def crosslink(contract, steps, paired, directory):
    by_case, by_mock = supplemental(paired, directory)
    by_ref = {str(row['scenario']) + '/' + row['stepId']: row for row in steps}
    mocks = {m['id']: m for m in contract['mocks']}
    result = references(contract)
    for source in result.values():
        basis, kind = source['basis'], source['kind']
        if kind == 'scenario':
            row = by_ref[basis]
            candidates = [dict(layer='newman', scenario=row['scenario'], stepId=row['stepId'],
                               requestId=row['requestId'], endpointId=row['endpointId'],
                               actualHttp=row['actualHttp'], actualCode=row['actualCode'],
                               observedShape=row.get('observedShape'), traceSha256=row['reportSha256'],
                               requestEvidence='response-reference-only')]
        elif kind == 'request':
            candidates = by_case[basis]
        else:
            candidates = by_mock[source['mockId']]
        response = mocks[source['mockId']]['response']
        expected_code, shape = response_shape(response)
        source.update(expectedHttp=response['code'], expectedCode=expected_code, evidence=[])
        for candidate in candidates:
            require(candidate['endpointId'] == source['endpointId'], f'Measured endpoint mismatch at {basis}')
            value = dict(candidate)
            value['fieldComparison'] = differences(shape, value.pop('observedShape'))
            value['httpMatches'] = response['code'] == value['actualHttp']
            value['codeMatches'] = expected_code == value['actualCode'] if expected_code is not None else None
            source['evidence'].append(value)
    return result


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    for name in ('scenarios', 'paired', 'traces', 'output'):
        parser.add_argument('--' + name, type=Path, required=True)
    args = parser.parse_args()
    contract, digest = load_contract()
    scenarios, paired = read(args.scenarios), read(args.paired)
    require(scenarios['mode'] == 'replay' and scenarios['commit'] == paired['commit'] and not paired['dirty']
            and scenarios['contractSha256'] == paired['contractSha256'] == digest, 'Mixed candidate or contract')
    rows = scenarios['rows']
    require(scenarios.get('orderedExecutions') == scenarios.get('shapes') == len(rows) and
            all(r.get('observedShape') and r.get('observedExecution') for r in rows),
            'Replay again with VOG_APIFOX_CAPTURE_SHAPES=1 to capture order and response types')
    expected = compare(contract, baseline())
    require(len(rows) == len(expected) and all(all(actual.get(k) == v for k, v in ref.items())
            for actual, ref in zip(rows, expected)), 'Different scenario index')
    result = crosslink(contract, rows, paired, args.traces)
    counts = Counter(v['kind'] for v in result.values())
    output = dict(commit=paired['commit'], contractSha256=digest, version=contract['version'],
                  variablesVerified=check_variables(contract), pageRequestsVerified=False,
                  scenarioIndexSha256=sha(args.scenarios), pairedSummarySha256=sha(args.paired),
                  sources=counts, rows=result)
    with args.output.open('x', encoding='utf-8') as stream:
        json.dump(output, stream, ensure_ascii=False, indent=2)
    print('Mapped references', dict(counts), 'without evidence', sum(not v['evidence'] for v in result.values()))


if __name__ == '__main__':
    main()
