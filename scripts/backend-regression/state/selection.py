"""Reviewed #287 state checks. Keys are scenario IDs and values are ORIGINAL 1-based positions."""
import sys
from pathlib import Path

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE.parent))
from verify_apifox import baseline, compare, compile_step, load_contract, require
from runner.compare import fingerprint

targets = {
    9147818: [3],
    9147858: [2, 3, 5, 8, 10],
    9147859: [1, 2, 5, 6, 7, 9, 10, 12, 13, 14],
    9147861: [2, 5, 6, 8, 10, 13],
    9147882: [13],
    9147883: [13, 20],
    9147884: [6, 8, 9, 12],
    9147885: [7, 8],
    9147886: range(2, 20),
    9147887: [3, 4, 5, 6, 7, 8, 9, 12, 13, 15, 16],
    9147888: [4],
    9147889: [3, 4],
    9147890: [4, 5, 6, 9, 11, 12, 13, 19, 20, 21, 27, 28, 31, 32, 35, 36, 38, 39, 40, 42, 44,
              46, 47, 48, 49, 51, 53, 54, 55, 56, 57, 58, 60, 61, 62, 64, 67, 68, 69, 70, 75, 77, 79, 81, 82, 83],
    9147897: [2, 3, 4, 5],
    9147899: [6, 7],
    9147900: [11],
    9147902: [5, 6],
    9147903: [5, 6],
    9147907: [2],
    9147908: [2, 3],
    9147909: range(2, 9),
    9147917: [2, 4, 5, 6, 8, 11, 13],
    9147918: [6],
    9147920: [2, 4, 5, 6, 7],
    9147921: [3, 4, 6],
    9147922: [3, 4, 5, 6, 9, 10, 11],
    9147923: [2, 4, 5, 6, 8],
    9147924: [4, 6, 7],
    9147925: [2, 3, 6, 8, 9],
    9147926: [3, 4, 6, 7, 8],
    9147927: [2, 4, 5, 6],
    9147928: [3],
    9147929: [2, 7],
    9147930: [3, 4, 5, 6, 7, 8, 13, 14, 15],
    9147931: [4, 5, 6, 10, 11, 12],
    9147957: [2],
    9147962: [6, 7, 9, 11, 14, 15, 17, 19, 22, 25],
    9147963: [3, 5, 6, 8, 10, 11],
    9147966: [6],
    9147967: [3, 4, 5, 6, 7],
    9147982: [4],
    9147983: [3],
    9147993: [3, 4],
    9148018: [17],
    9148020: [3, 4, 5],
    9148021: [7, 8],
    9148023: [6],
    9148025: [13],
    9148026: [17],
    9148029: [16, 17],
    9148030: [10, 16],
    9148031: [8, 9, 10],
    9148032: [11, 16],
    9148033: [17, 18],
    9148034: [13, 14, 15, 16],
    9148041: [3, 13, 14, 15],
    9148101: [11],
}

plans = {
    'core': [n for n in targets if n <= 9147931],
    'settings': [9147957, 9147962, 9147963, 9147966, 9147967],
    'corrupt': [9147982, 9147983],
    'network': [9147993],
    'gb': [9148018, 9148020, 9148021, 9148023],
    'onvif': [9148025, 9148026, 9148029, 9148030, 9148031, 9148032, 9148033],
    'media': [9148034],
    'cloud': [9148041],
    'map': [9148101],
}
# No access to either Tianyan route, including in shared groups. Keep version management.
positions = {9147888: {1, 4, 6, 7}, 9148101: {1, 2, 3, 11, 13},
             9148031: set(range(1, 20)) - {12, 13}}


def select(names):
    chosen = set()
    for key in names:
        ids = plans.get(key, [int(key)] if key.isdecimal() else [])
        require(ids and set(ids) <= targets.keys() and chosen.isdisjoint(ids), 'Invalid or overlapping selection: ' + key)
        chosen.update(ids)
    require(chosen, 'Specify one or more scenario IDs or groups')
    return chosen


def sequence(selected):
    for sid in selected:
        if sid == 9147859:
            yield 9147856, {1}  # an independent observer, never add auth to the denied requests
        yield sid, positions.get(sid)
        if sid == 9147859:
            yield 9147856, {7, 8}


def prepare(chosen):
    contract, _ = load_contract()
    approved = baseline()
    rows = compare(contract, approved)
    index = {(r['scenario'], r['step']): r for r in rows}
    groups = {g['id']: g for g in contract['scenarioIndex']}
    batches = {}
    for key, ids in plans.items():
        selected = [n for n in ids if n in chosen]
        if not selected:
            continue
        if key == 'gb' and set(selected) & {9148018, 9148020, 9148021}:
            selected.insert(0, 9148017)  # same device, catalog, node and loopback
        if key == 'settings' and 9147967 in selected and 9147966 not in selected:
            selected.insert(selected.index(9147967), 9147966)  # saved base-map credential
        batch = batches[key] = []
        for sid, include in sequence(selected):
            for step in groups[sid]['steps']:
                pos = step['number']
                if include is not None and pos not in include:
                    continue
                row = index[sid, pos]
                item, checks = compile_step((sid, pos), step['customHttpRequest'])
                url = item['request']['url']
                require('/tianyan/' not in url and ('/vision/' not in url or '/vision/plugin-' in url),
                        'Suspended business route')
                require(checks >= 2 and fingerprint(item) == row['fingerprint'], 'Unexpected compiled item')
                batch.append(dict(**item, name=f"{sid}/{row['stepId']}", scenario=sid, position=pos, tests=checks,
                                  requestId=row['requestId'], fingerprint=row['fingerprint'],
                                  observe=sid in chosen and pos in targets[sid]))
    actual = [(s['scenario'], s['position']) for b in batches.values() for s in b if s['observe']]
    require(actual and sorted(actual) == sorted((n, i) for n in chosen for i in targets[n]), 'Incomplete selection')
    return batches


def readbacks():
    """Additional status reads reuse paths of reviewed GET requests, with current synthetic bindings."""
    contract, _ = load_contract()
    approved = baseline()
    grouped = {g['id']: g for g in contract['scenarioIndex']}
    paths = {}
    for key, (sid, pos) in {
        'codes': (9147856, 2), 'labConfig': (9147887, 2), 'pushConfig': (9147887, 11), 'pushStatus': (9147887, 14),
        'server': (9147926, 5), 'presence': (9148026, 13), 'route': (9147967, 9),
    }.items():
        group = grouped[sid]
        item, _ = compile_step((sid, pos), group['steps'][pos - 1]['customHttpRequest'])
        original = next(g for g in approved.values() if g['id'] == sid)
        require(fingerprint(item) == original['steps'][pos - 1] and item['request']['method'] == 'GET',
                'Unapproved read-back URL')
        paths[key] = item['request']['url']
    return paths
