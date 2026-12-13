"""Check the suite inventory and identity before publishing counts only."""
import json
import os
import sys
from pathlib import Path


def summarize(out, revision, digest):
    main, *extensions = [json.loads((out / group / 'summary.json').read_bytes())
                         for group in ('main', 'map', 'edge')]
    if not (main['allSuites'] and main['passed'] and main['commit'] == revision
            and main['jarSHA256'] == digest and main['totals'] == dict(
                groupCount=163, requests=2139, assertions=6953, failures=0, failedSteps=0)):
        raise ValueError('Main batch did not pass in full')
    totals = dict(scenarios=163, requests=2139, assertions=6953)
    for batch, expected in zip(extensions, [(4, 79, 211), (2, 25, 78)]):
        counts = (len(batch['groups']), batch['requests'], batch['assertions'])
        if (counts != expected or batch['source'] != revision or batch['artifact'] != digest
                or batch['failedAssertions'] or batch['failedSteps'] or not batch['providerLedgerExact']):
            raise ValueError('Extension failed or differs from the candidate')
        for key, count in zip(totals, counts):
            totals[key] += count
    return dict(commit=revision, jarSHA256=digest, **totals, failures=0)


def verify_routes(out, runtime, new_routes):
    work = out / 'main/work'
    core = json.loads((work / 'core/coverage.json').read_bytes())
    if len(core) != 430 or any(row['best'] not in {'response', 'error', 'denied'} for row in core):
        raise ValueError('Incomplete default route evidence')
    measured = {row['method'] + ' ' + row['path'] for row in core}
    cloud = json.loads((work / 'cloud/evidence/summary.json').read_bytes())
    measured.update(cloud['verifiedOptionalRoutes'])
    for name in ('map', 'edge'):
        rows = json.loads((out / name / 'summary.json').read_bytes())['routes']
        measured.update(key for key, value in rows.items() if value['steps'] and not value['failedSteps'])
    if (len(measured) != 442 or measured & new_routes or measured | new_routes != runtime):
        raise ValueError('Scenario coverage differs from registered routes')
    return len(measured | new_routes)


if __name__ == '__main__':
    path = Path(sys.argv[1])
    result = summarize(path, os.environ['TESTED_COMMIT'], os.environ['VGL_SHA'])
    here = Path(__file__).resolve().parent
    registered = json.loads((here / 'runtime.json').read_bytes())['routes']
    report = here.parents[1] / 'voglander-web/target/runtime-routes-v1.json'
    result['coveredRoutes'] = verify_routes(path, set(registered), set(json.loads(report.read_bytes())['routes']))
    (path / 'summary.json').write_text(json.dumps(result, indent=2) + '\n')
    print(result)
