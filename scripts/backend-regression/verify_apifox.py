#!/usr/bin/env python3
"""Compare a private Apifox freeze with the approved collections, then bind every step to an actual Newman result.

No exported JavaScript or URL is executed here. Only previously reviewed runner inputs are executable.
"""
import argparse
import hashlib
import json
import os
import re
import subprocess
from pathlib import Path
from urllib.parse import unquote

from runner.compare import fingerprint
from summary import summarize

HERE = Path(__file__).resolve().parent
ORIGIN = 'http://127.0.0.1:19091'
REFERRERS = {(9148101, 8), (9148101, 12), (9148103, 12), (9148103, 15),
             (9148103, 22), (9148107, 5), (9148107, 6), (9148107, 7)}
REFERRER_SCRIPT = (r'const origin = pm.request.url.toString().match(/^https?:\/\/[^/?#]+/i)[0]; '
                   'pm.variables.set("vglMapReferrer", origin + "/map?view=sample");')
SNAPSHOT = (9147890, 66)
# Canonical SHA-256 of all 15 sorted [scenario-document SHA, compiled collection SHA] pairs from #274.
DOCUMENT_PAIRS_SHA = '82e52085b197040c55e6065d88273a151e636328eb7fb35b9e86a69c531dcea1'
# Only allow the audited dynamic-origin assertion that is equivalent on the runner's fixed origin.
SNAPSHOT_SCRIPT_SHA = '8c1839e3b72ce2f7d5184eccbc061fd974b34098320d880d56de0cbe284ce363'
SNAPSHOT_SUFFIX = r'e(d).to.match(/^http:\/\/127\.0\.0\.1:19091\/snapshots\/snapshot_\d+\.jpg$/);});'


def require(condition, message):
    if not condition:
        raise ValueError(message)


def sha(path):
    return hashlib.sha256(path.read_bytes()).hexdigest()


def read(path):
    return json.loads(path.read_bytes())


def load_contract():
    path = Path(os.environ['VOG_APIFOX_CONTRACT'])
    require(path.is_file() and not path.is_symlink(), 'Use a private regular contract file')
    raw = path.read_bytes()
    digest = hashlib.sha256(raw).hexdigest()
    require(digest == os.environ['VOG_APIFOX_SHA256'], 'Wrong contract SHA-256')
    frozen = json.loads(raw)
    require((frozen['projectId'], frozen['branchId']) == (6629203, 6336767), 'Wrong project or branch')
    return frozen, digest


def baseline():
    groups = read(HERE / 'runner/apifox.json')['groups']
    for batch, first, suite in [('map', 9148100, 47660), ('edge', 9148107, 47661)]:
        collection = read(HERE / batch / 'collection.json')
        for index, entry in enumerate(collection['item']):
            name = entry['name']
            require(name not in groups, 'Duplicate extension')
            groups[name] = dict(suite=suite, id=first + index,
                                steps=[fingerprint(i) for i in entry['item']])
    require(len(groups) == 169 and sum(len(g['steps']) for g in groups.values()) == 2243,
            'Unexpected backend inventory')
    return groups


def scripts(items):
    result = []
    for item in items:
        require(item['type'] == 'customScript' and item['enable'] is True, 'Inactive or unreviewed script')
        result.append(item['data'])
    return result


def compile_step(location, request):
    params = request['parameters']
    require(not any(params[k] for k in ('path', 'query', 'cookie')) and
            not request['commonParameters'] and not request['securityScheme'] and
            not request['advancedSettings'] and request['auth'] == {'type': 'noauth'},
            f'Unexpected overrides at {location}')
    require(request['path'].startswith('/') and not request['path'].startswith('//'), 'Expected relative path')
    headers = []
    for header in params['header']:
        require(header['enable'] is True, 'Disabled header')
        headers.append(dict(key=header['name'], value=header['value']))
    body = request['requestBody']
    mime = body['type']
    compiled = dict(method=request['method'].upper(), url=ORIGIN + request['path'], header=headers)
    if mime == 'multipart/form-data':
        parts = []
        for field in body['parameters']:
            require(field['enable'] is True and field['type'] in ('string', 'file'), 'Unsupported form field')
            if field['type'] == 'file':
                parts.append(dict(key=field['name'], type='file', src=field['value']))
            else:
                parts.append(dict(key=field['name'], type='text', value=field['value']))
        compiled['body'] = dict(mode='formdata', formdata=parts)
    elif mime in ('application/json', 'text/plain'):
        if not any(h['key'].lower() == 'content-type' for h in headers):
            headers.append(dict(key='Content-Type', value=mime))
        compiled['body'] = dict(mode='raw', raw=body['data'])
    else:
        require(body == {'type': 'none'}, 'Unsupported request body')

    pre, post = scripts(request['preProcessors']), scripts(request['postProcessors'])
    require(len(post) == 1, 'Missing test script')
    if location in REFERRERS:
        refs = [h for h in headers if h['key'].lower() == 'referer']
        require(pre == [REFERRER_SCRIPT] and len(refs) == 1 and refs[0]['value'] == '{{vglMapReferrer}}',
                'Unreviewed map origin change')
        refs[0]['value'] = ORIGIN + '/map?view=sample'
        pre = []
    if location == SNAPSHOT:
        require(hashlib.sha256(post[0].encode()).hexdigest() == SNAPSHOT_SCRIPT_SHA,
                'Unreviewed snapshot origin change')
        post[0] = post[0].split('const origin=', 1)[0] + SNAPSHOT_SUFFIX
    events = [dict(listen=kind, script=dict(exec=[source]))
              for kind, sources in [('prerequest', pre), ('test', post)] for source in sources]
    return dict(request=compiled, event=events), post[0].count('pm.test(')


def step_hash(location, request):
    item, assertions = compile_step(location, request)
    return fingerprint(item), assertions


def compare(contract, groups):
    by_id = {group['id']: (name, group) for name, group in groups.items()}
    endpoints = {e['id']: e for e in contract['endpoints']}
    require(len(endpoints) == len(contract['endpoints']), 'Duplicate endpoint ID')
    scenarios = contract['scenarioIndex']
    require(len(scenarios) == len(by_id) and {g['id'] for g in scenarios} == set(by_id),
            'Incomplete or duplicate scenario selection')
    rows, seen_requests = [], set()
    for group in scenarios:
        sid = group['id']
        name, original = by_id[sid]
        steps = group['steps']
        require(original['suite'] == group['suite'] and len(steps) == len(original['steps']) and
                len({step['id'] for step in steps}) == len(steps), f'Invalid suite or steps {sid}')
        for number, step in enumerate(steps, 1):
            key = sid, number
            require(step['type'] == 'customHttp' and step['disable'] is False and
                    step['number'] == number and step['id'] and step['requestId'] not in seen_requests,
                    f'Missing, inactive, duplicate or reordered step {key}')
            seen_requests.add(step['requestId'])
            request = step['customHttpRequest']
            if step['endpointId'] is not None:
                endpoint = endpoints.get(step['endpointId'])
                require(endpoint and endpoint['method'] == request['method'], f'Invalid endpoint method {key}')
                route = endpoint['path']
                pattern = '[^/]+'.join(re.escape(part) for part in re.split(r'\{[^{}]+\}', route))
                pattern = pattern.replace(r'\*\*', '.*').replace(r'\*', '[^/]*')
                require(re.fullmatch(pattern, unquote(request['path'].split('?', 1)[0])), f'Invalid endpoint path {key}')
            stamp, checks = step_hash(key, request)
            require(stamp == original['steps'][number - 1], f'Request or assertion changed at {key}')
            rows.append(dict(scenario=sid, group=name, step=number, stepId=step['id'], requestId=step['requestId'],
                             endpointId=step['endpointId'], fingerprint=stamp, checks=checks,
                             originNormalized=key in REFERRERS or key == SNAPSHOT))
    return rows


def verify_execution(item, actual, position):
    """Compare Newman evidence, including its zero-based cursor, against a compiled item."""
    name = item.get('name')
    require(isinstance(name, str) and name.strip(), 'Missing compiled item name')
    require(isinstance(actual, dict) and
            type(actual.get('position')) is int and actual['position'] == position and
            type(actual.get('iteration')) is int and actual['iteration'] == 0 and
            actual.get('method') == item['request']['method'] and
            actual.get('itemNameSha256') == hashlib.sha256(name.encode('utf-8')).hexdigest() and
            actual.get('skipped') is False and actual.get('requestError') is False and
            type(actual.get('skippedAssertions')) is int and actual['skippedAssertions'] == 0,
            f'Missing, skipped or reordered Newman execution at position {position}')


def verify_replay(folder, commit, artifact, groups):
    totals = summarize(folder, commit, artifact)
    capture = read(folder / 'main/summary.json').get('captureShapes', False)
    require(type(capture) is bool, 'Invalid observation mode')
    summary = read(folder / 'summary.json')
    require(all(summary[k] == v for k, v in totals.items()) and summary['coveredRoutes'] == 476,
            'Incomplete run summary')
    measured, documents = {}, []
    for path in sorted(folder.rglob('*collection.json')):
        relative = path.relative_to(folder)
        if {'onvif-repro', 'minimal'} & set(relative.parts):
            continue  # Deliberate duplicate reductions, never counted as new coverage.
        result_path = path.parent / 'result.json'
        report = read(result_path)
        scenario = (path.parent.parent if path.name == 'result-collection.json' else path.parent) / 'scenarios.json'
        require(report['scenarioSHA256'] == sha(scenario), f'Mixed source scenarios {relative}')
        documents.append((report['scenarioSHA256'], report['collectionSHA256']))
        require(report['collectionSHA256'] == sha(path) and not report['failures'] and
                report.get('exitCode', 0) == 0, f'Mixed or failed replay {relative}')
        report_sha = sha(result_path)
        index, checks = 0, 0
        for group in read(path)['item']:
            name = group['name']
            require(name in groups and [fingerprint(item) for item in group['item']] == groups[name]['steps'],
                    f'Unexpected collection group {name}')
            for number, item in enumerate(group['item'], 1):
                key = groups[name]['id'], number
                require(index < len(report['executions']), f'Missing execution {key}')
                record = report['executions'][index]
                if capture:
                    verify_execution(item, record.get('observedExecution'), index)
                    require(record.get('observedShape'), f'Missing type evidence {key}')
                else:
                    require('observedExecution' not in record and 'observedShape' not in record,
                            'Observation mode does not match the main report')
                index += 1
                assertions = sum('\n'.join(ev['script']['exec']).count('pm.test(')
                                 for ev in item['event'] if ev['listen'] == 'test')
                require(key not in measured and record['step'] == index and
                        record['assertions'] == assertions >= 2 and not record['failed']
                        and not record.get('requestError') and record.get('routeOK', True)
                        and record.get('requestSecretsAbsent', True) and 100 <= record['status'] < 600,
                        f'Failed, duplicate or absent assertion {key}')
                checks += assertions
                measured[key] = dict(actualHttp=record['status'], actualCode=record.get('code'),
                                     observedShape=record.get('observedShape'),
                                     observedExecution=record.get('observedExecution'),
                                     assertions=assertions, report=str(result_path.relative_to(folder)),
                                     scenarioSha256=report['scenarioSHA256'], collectionSha256=report['collectionSHA256'],
                                     reportSha256=report_sha, execution=index)
        require(index == report['requests'] == len(report['executions']) and checks == report['assertions'],
                f'Incomplete collection {relative}')
    canonical = json.dumps(sorted(documents), separators=(',', ':')).encode()
    require(len(documents) == 15 and hashlib.sha256(canonical).hexdigest() == DOCUMENT_PAIRS_SHA,
            'Source scenarios or compiled collections changed')
    require(len(measured) == totals['requests'] and
            sum(r['assertions'] for r in measured.values()) == totals['assertions'], 'Totals disagree')
    return measured


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--replay', type=Path, help='Fresh successful isolated replay folder')
    parser.add_argument('--output', type=Path, required=True, help='New private output file')
    args = parser.parse_args()
    contract, digest = load_contract()
    groups = baseline()
    rows = compare(contract, groups)
    commit = subprocess.check_output(['git', 'rev-parse', 'HEAD'], cwd=HERE, text=True).strip()
    result = dict(version=contract['version'], contractSha256=digest, commit=commit, rows=rows,
                  stepsWithoutEndpoint=sum(row['endpointId'] is None for row in rows), mode='inputs-only')
    if args.replay:
        artifact = sha(HERE.parents[1] / 'voglander-web/target/voglander.jar')
        observed = verify_replay(args.replay, commit, artifact, groups)
        for row in rows:
            value = observed[row['scenario'], row['step']]
            require(value['assertions'] == row['checks'], 'Unexpected number of assertions')
            row.update(value)
        main_summary = read(args.replay / 'main/summary.json')
        require(main_summary['runnerSHA256'] == sha(HERE / 'runner/checksums.json'), 'Different approved runner')
        require(not subprocess.check_output(['git', 'status', '--porcelain'], cwd=HERE), 'Use a clean checkout')
        shapes = sum(bool(row.get('observedShape')) for row in rows)
        ordered = sum(bool(row.get('observedExecution')) for row in rows)
        require(ordered == shapes == (len(rows) if main_summary['captureShapes'] else 0),
                'Incomplete field or order observations')
        result.update(mode='replay', jarSha256=artifact, shapes=shapes, orderedExecutions=ordered,
                      documentPairsSha256=DOCUMENT_PAIRS_SHA)
    with args.output.open('x', encoding='utf-8') as handle:
        json.dump(result, handle, ensure_ascii=False, indent=2)
    print(result['mode'], len(groups), 'scenarios,', len(rows), 'requests,',
          sum(row['checks'] for row in rows), 'assertions,', digest)


if __name__ == '__main__':
    main()
