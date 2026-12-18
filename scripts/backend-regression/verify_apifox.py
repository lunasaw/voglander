"""Validate the private v4 export against reviewed request and script fingerprints before selection."""
import hashlib
import json
import os
import re
from pathlib import Path
from urllib.parse import unquote

from runner.compare import fingerprint

HERE = Path(__file__).resolve().parent
ORIGIN = 'http://127.0.0.1:19091'
REFERRERS = {(9148101, 8), (9148101, 12), (9148103, 12), (9148103, 15),
             (9148103, 22), (9148107, 5), (9148107, 6), (9148107, 7)}
REFERRER_SCRIPT = (r'const origin = pm.request.url.toString().match(/^https?:\/\/[^/?#]+/i)[0]; '
                   'pm.variables.set("vglMapReferrer", origin + "/map?view=sample");')
SNAPSHOT = (9147890, 66)
V4_SHA256 = '6dd606ff555837ffb26a1ff3d434a660cdc782e9073bd8035bc9e6038968d71f'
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
    require(digest == os.environ['VOG_APIFOX_SHA256'] == V4_SHA256, 'Wrong contract SHA-256')
    frozen = json.loads(raw)
    require((frozen['projectId'], frozen['branchId']) == (6629203, 6336767), 'Wrong project or branch')
    require(frozen['version'] == 'vog-paired-287-v4', 'Wrong freeze version')
    return frozen, digest


def unselected_supplements(contract):
    """The v4 httpApiCase extension is distinct from the reviewed customHttp inventory."""
    result = []
    for group in contract['supplementalScenarios']:
        steps = group['steps']
        require(all(s['type'] == 'http' and s['bindType'] == 'API' and s['disable'] is False for s in steps),
                'Unexpected supplemental case type')
        assertions = sum(script.count('pm.test(') for s in steps
                         for script in scripts(s['httpApiCase']['postProcessors']))
        result.append(dict(scenario=group['id'], steps=len(steps), assertions=assertions))
    require([(s['scenario'], s['steps'], s['assertions']) for s in result] ==
            [(9149238, 3, 11), (9149239, 19, 66)], 'Unexpected supplemental inventory')
    return result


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
