"""Check or install a reviewed Voglander Apifox release without network access."""
import argparse
import base64
import hashlib
import json
from pathlib import Path
import re
import subprocess
import tempfile

HERE = Path(__file__).resolve().parent
RESOURCES = HERE.parents[1] / 'voglander-web/src/test/resources/apifox'
SHARED = RESOURCES / 'shared'
FILES = ('contract.json', 'lock.json')


def require(condition, message):
    if not condition:
        raise ValueError(message)


def unique(items):
    result = dict(items)
    require(len(items) == len(result), 'Duplicate JSON key in Apifox input')
    return result


def parse(raw):
    return json.loads(raw, object_pairs_hook=unique)


def release(directory):
    require(all((directory / f).is_file() and not (directory / f).is_symlink() for f in FILES),
            'Missing Apifox release or unexpected symlink')
    return tuple((directory / f).read_bytes() for f in FILES)


def indexed(rows):
    table = {row['id']: row for row in rows}
    require(table and len(table) == len(rows) and all(type(i) is int and i > 0 for i in table),
            'Invalid or duplicate Apifox ID')
    return table


def check_routes(operations, routes):
    # Spring records both aliases. Apifox documents the Tianyan operation once.
    missing = []
    for route in routes:
        method, path = route.split(' ', 1)
        if method in ('ANY', '*') and path in ('/api/tianyan/v1/**', '/tianyan/v1/**'):
            if all((m, path) in operations for m in ('GET', 'POST', 'PUT', 'DELETE', 'PATCH', 'HEAD', 'OPTIONS')):
                continue
        if path.startswith('/api/tianyan/v1/') and (method, path) not in operations:
            path = path[4:]
        # Spring path constraints belong to the parameter schema in Apifox.
        path = re.sub(r'\{(\w+):(?:[^{}]|\{\d+(?:,\d*)?\})+\}', r'{\1}', path)
        if (method, path) not in operations:
            missing.append(route)
    require(not missing, 'Define these backend routes in Apifox first: ' + ', '.join(sorted(missing)))


def check_device_export(rules):
    # The MockMvc suite retains its own reviewed scenario steps and assertions.
    # Prove that every independent response (including CRLF CSV) still matches.
    folder = RESOURCES / '435'
    samples = parse((folder / 'responses.json').read_bytes())
    require(len(samples) == len({s['mockId'] for s in samples}) == 11, 'Incomplete #435 corpus')
    for sample in samples:
        row = rules[sample['mockId']]
        response = row['response']
        require((row['apiDetailId'], response['code'], response['bodyData']) ==
                (sample['endpointId'], sample['httpCode'], sample['raw']),
                'MockMvc and shared Mock differ: ' + str(sample['mockId']))
    csv = rules[17919742]
    require(csv['apiDetailId'] == 550016273 and csv['response']['code'] == 200
            and csv['response']['bodyData'].encode() == base64.b64decode(
                (folder / '17919742.csv.b64').read_bytes().strip(), validate=True),
            'MockMvc and shared CSV differ')


def added_routes(base):
    require(re.fullmatch(r'[0-9a-f]{40}', base), 'Expected a full PR base SHA')
    path = 'scripts/governance/api/baseline.json'
    root = HERE.parents[1]
    previous = parse(subprocess.check_output(['git', 'show', base + ':' + path], cwd=root))
    current = parse((root / path).read_bytes())
    return current['routes'].keys() - previous['routes'].keys()


DEFERRED = re.compile(r'/(?:synthetic-vision|vision|vision-evidence|tianyan)(?:/|$)')


def check_fields(value, schema, definitions, path):
    """Check the declared JSON fields without printing data from the response."""
    if '$ref' in schema:
        name = schema['$ref'].removeprefix('#/definitions/')
        require(name in definitions, f'{path}: unresolved schema reference')
        schema = definitions[name]
    kind = schema.get('type')
    if value is None:
        require(not kind or schema.get('nullable'), f'{path}: unexpected null')
        return
    types = {'integer': (int,), 'number': (int, float), 'boolean': (bool,),
             'object': (dict,), 'string': (str,), 'array': (list,)}
    if kind in types:
        require(type(value) in types[kind], f'{path}: expected {kind}')
    if 'enum' in schema:
        require(value in schema['enum'], f'{path}: unexpected enum member')
    if isinstance(value, dict):
        for key in schema.get('required', []):
            require(key in value, f'{path}.{key}: missing required field')
        for key, child in schema.get('properties', {}).items():
            if key in value:
                check_fields(value[key], child, definitions, f'{path}.{key}')
    if isinstance(value, list) and 'items' in schema:
        for item in value:
            check_fields(item, schema['items'], definitions, path + '[]')


def check_response_statuses(endpoints, spec, rules, bindings):
    # Deferred pages also use shared endpoints, notably the device map.
    active = {v for k, v in bindings.items() if not re.match(
        r'^(?:page:(?:SyntheticFaceRoute|Vision\w+|TianyanWorkbench)|legacy:vision-tasks-smoke):', k)}
    counts = {'contract': 0, 'replay': 0}
    for mock_id, rule in rules.items():
        endpoint = endpoints[rule['apiDetailId']]
        if mock_id not in active or DEFERRED.search(endpoint['path']):
            continue
        if 'replayOnly' in rule:
            require(rule['replayOnly'] in ('history', 'fault', 'legacy', 'preview', 'projection'),
                    f'Unknown replay category for Mock {mock_id}')
            counts['replay'] += 1
            continue
        status = rule['response']['code']
        responses = spec['operations'][str(endpoint['id'])]['responses']
        matched = next((row for row in responses if row['code'] == status), None)
        require(matched is not None,
                f'Undeclared HTTP {status} for Mock {mock_id} on {endpoint["path"]}')
        if rule['response']['bodyType'] == 'json':
            value = parse(rule['response']['bodyData'])
            check_fields(value, matched['schema'], spec['definitions'], f'Mock {mock_id}')
        counts['contract'] += 1
    require(counts['contract'], 'No contract responses')
    print(counts['contract'], 'declared HTTP responses,', counts['replay'], 'replay or projection rules')


def verify(files, *, expected=None, base=None):
    raw, metadata = files
    lock = parse(metadata)
    digest = hashlib.sha256(raw).hexdigest()
    require(digest == lock['sha256'] and (expected is None or expected == digest),
            'Apifox snapshot SHA-256 mismatch')
    data = parse(raw)
    require(data['projectId'] == 6629203 and data['branchId'] == 6336767
            and re.fullmatch(r'vog-shared-[a-f0-9]{16}', data['version'])
            and re.fullmatch(r'[a-f0-9]{64}', data['exportSha256']), 'Wrong Apifox source')
    require(lock == {**{k: data[k] for k in ('projectId', 'branchId', 'version', 'exportSha256')},
                     'sha256': digest}, 'Apifox lock metadata mismatch')
    endpoints = indexed(data['endpoints'])
    operations = {(e['method'].upper(), e['path']) for e in endpoints.values()}
    require(len(operations) == len(endpoints), 'Duplicate Apifox operation')
    spec = data['spec']
    require(spec['definitions'] and spec['operations'].keys() == {str(i) for i in endpoints}
            and all(row['responses'] and 'requestBody' in row and 'parameters' in row
                    for row in spec['operations'].values()), 'Incomplete Apifox schemas')
    rules = indexed(data['mocks'])
    require(set(data['bindings'].values()) == rules.keys(), 'Missing or unbound Apifox Mock')
    for rule in rules.values():
        response = rule['response']
        require(rule['apiDetailId'] in endpoints and 200 <= response['code'] <= 599
                and response['bodyType'] in ('json', 'raw') and isinstance(response['bodyData'], str),
                'Invalid Mock ' + str(rule['id']))
        if response['bodyType'] == 'json':
            parse(response['bodyData'])
    routes = parse((HERE / 'runtime.json').read_bytes())['routes']
    active = {(e['method'].upper(), e['path']) for i, e in endpoints.items()
              if spec['operations'][str(i)]['status'] != 'obsolete'}
    require(routes, 'Empty backend route inventory')
    check_routes(active, routes)
    # Conditional routes may be absent from the default runtime inventory.
    baseline = parse((HERE.parent / 'governance/api/baseline.json').read_bytes())['routes']
    scoped = {r for r in set(routes) | set(baseline) if not DEFERRED.search(r)}
    require(scoped, 'Empty contract inventory')
    check_routes(active, scoped)
    print(len(scoped), 'non-deferred routes')
    if base:
        additions = added_routes(base)
        check_routes(active, additions)
        print(len(additions), 'new API baseline routes')
    check_device_export(rules)
    check_response_statuses(endpoints, spec, rules, data['bindings'])
    print(data['version'], digest, len(endpoints), 'operations,', len(rules), 'Mocks,',
          len(routes), 'runtime routes, 12 device export samples')


def install(source, expected):
    files = release(source)
    verify(files, expected=expected)
    SHARED.mkdir(exist_ok=True)
    with tempfile.TemporaryDirectory(dir=SHARED) as staging:
        for name, content in zip(FILES, files):
            (Path(staging) / name).write_bytes(content)
        for name in FILES:
            (Path(staging) / name).replace(SHARED / name)


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--base', help='Also check API baseline additions since this commit')
    parser.add_argument('--install', type=Path, help='External sanitized release directory')
    parser.add_argument('--sha256', help='Independently reviewed snapshot SHA-256')
    args = parser.parse_args()
    if (args.install is None) != (args.sha256 is None):
        parser.error('--install and --sha256 must be provided together')
    if args.install is not None:
        if args.base:
            parser.error('Use --base during CI verification only')
        install(args.install, args.sha256)
        require(release(SHARED) == release(args.install), 'Installed release differs from source')
    else:
        verify(release(SHARED), base=args.base)
