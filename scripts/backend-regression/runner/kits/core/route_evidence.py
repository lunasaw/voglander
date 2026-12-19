"""Keep the frozen HTTP scenarios separate from the new MockMvc contracts."""
import csv
import hashlib


EXPORT_ROUTES = frozenset({'POST /api/v1/device-exports', 'GET /api/v1/device-exports/{taskId}/file'})
FROZEN_SHA = '86b694176acc39483df975864bbfe87146dc11b2e72010049736f2d7eea7aa81'


def core_routes(rows, source):
    data = source.read_bytes()
    if hashlib.sha256(data).hexdigest() != FROZEN_SHA:
        raise ValueError('Changed 1213 route inventory')
    pairs = csv.reader(data.decode('utf-8').splitlines())
    next(pairs)
    original = {method + ' ' + path for method, path in pairs}
    observed = {row['method'] + ' ' + row['path']: row for row in rows}
    if (len(original) != 430 or len(observed) != len(rows) or original & EXPORT_ROUTES
            or observed.keys() != original | EXPORT_ROUTES):
        raise ValueError('Missing, duplicate or unexpected core route')
    for route in original:
        row = observed[route]
        levels = {check['level'] for check in row['checks']}
        if row['best'] not in levels or not levels <= {'response', 'error', 'denied'}:
            raise ValueError(f'Incomplete HTTP evidence for {route}')
    for route in EXPORT_ROUTES:
        if observed[route]['checks'] != [] or observed[route]['best'] != 'none':
            raise ValueError(f'Unexpected HTTP evidence for {route}')
    return original
