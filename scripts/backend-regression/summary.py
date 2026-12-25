"""Check the suite inventory and identity before publishing counts only."""
import hashlib
import json
import os
from pathlib import Path
import subprocess
import sys
import time
import xml.etree.ElementTree as ET

from runner.kits.core.route_evidence import EXPORT_ROUTES, core_routes


HERE = Path(__file__).resolve().parent
ROOT = HERE.parents[1]
WEB = ROOT / 'voglander-web'
EXPORT_CLASS = 'io.github.lunasaw.voglander.service.task.DeviceExportContractTest'
EXPORT_CASES = {
    'submitsReplaysReadsAndDownloadsThroughMvc',
    'historicalNullAndNamedSubjectsKeepTheirListAndControlContracts',
    'rejectsClientOverridesConflictsMissingFilesAndStoreFailures',
    'deniesWeakIdentityOrGrantAndRejectsEverySubmissionWithoutRuntime',
    'taskCenterHidesOnlyThePrivateSubjectOnRevocationOrReadFailure',
    'preservesHistoricalExecutionHintsButDoesNotPublishDeviceExports',
    'twoSimultaneousRequestsUseOneDatabaseWinner',
    'parsesFiveBatchesAsFourQuotedColumnsAndIgnoresLaterInserts',
    'enforcesIndependentByteAndRowLimitsWithoutTruncation',
    'rejectsChangedReferencesCorruptionAndExactExpiryAndCleansOnlyExpiredRows',
    'boundsTransientRetriesAndRejectsLostLeaseOrRevokedGrantDuringProcessing',
    'rollsBackPromotionAndCompensatesOnlyTheFailedGeneration',
    'leasesRetryThenTerminalizeOnlyThePrivateSubjectWithNoOrphanDownload',
    'revocationOrCancellationAfterStagingDiscardsOnlyTheCurrentPrivateFile',
} | {f'legacyRoutesStayRetired(String, String)[{i}]' for i in range(1, 19)}


def snapshot_exports(revision, digest, cutoff_ns):
    head = subprocess.check_output(['git', 'rev-parse', 'HEAD'], cwd=ROOT, text=True).strip()
    jar = WEB / 'target/voglander.jar'
    xml = WEB / f'target/surefire-reports/TEST-{EXPORT_CLASS}.xml'
    if (revision != head or not xml.is_file() or xml.is_symlink() or xml.parent.is_symlink()
            or not jar.is_file() or jar.is_symlink()):
        raise ValueError('Missing device export artifacts or changed candidate')
    if 'GOV_STARTED_NS' in os.environ or os.environ.get('GITHUB_ACTIONS'):
        started = int(os.environ.get('GOV_STARTED_NS', '0'))
    else:
        # Local clean verify creates the test class before Surefire runs.
        reflog = subprocess.check_output(['git', 'rev-parse', '--git-path', 'logs/HEAD'], cwd=ROOT, text=True)
        compiled = WEB / 'target/test-classes' / (EXPORT_CLASS.replace('.', '/') + '.class')
        started = max((ROOT / reflog.strip()).stat().st_mtime_ns, compiled.stat().st_mtime_ns)
    # Reproducible JARs may have a fixed timestamp. Bound the report by the start of replay.
    report = xml.stat()
    if not 0 < started <= report.st_mtime_ns <= cutoff_ns <= time.time_ns():
        raise ValueError('Device export evidence outside the candidate build and replay window')
    artifact = hashlib.sha256()
    with jar.open('rb') as stream:
        for block in iter(lambda: stream.read(1024 * 1024), b''):
            artifact.update(block)
    if artifact.hexdigest() != digest:
        raise ValueError('Device export artifact differs from replay')
    evidence = export_cases(xml.read_bytes())
    identity = [revision, digest, started, cutoff_ns, report.st_mtime_ns, report.st_ctime_ns,
                report.st_ino, evidence['sha256']]
    fingerprint = hashlib.sha256(json.dumps(identity).encode('ascii')).hexdigest()
    return evidence, f'{cutoff_ns}:{fingerprint}'


def verify_exports(revision, digest, snapshot):
    cutoff_ns = int(snapshot.partition(':')[0])
    evidence, current = snapshot_exports(revision, digest, cutoff_ns)
    if current != snapshot:
        raise ValueError('Device export evidence changed during replay')
    return evidence


def export_cases(data):
    suite = ET.fromstring(data)
    cases = suite.findall('testcase')
    expected = dict(name=EXPORT_CLASS, tests='32', failures='0', errors='0', skipped='0')
    bases = suite.findall("./properties/property[@name='basedir']")
    if (suite.tag != 'testsuite' or any(suite.get(k) != v for k, v in expected.items())
            or [item.get('value') for item in bases] != [str(WEB)]
            or len(cases) != 32 or {case.get('name') for case in cases} != EXPORT_CASES
            or any(case.get('classname') != EXPORT_CLASS for case in cases)
            or any(node.tag in {'error', 'failure', 'skipped', 'flakyError', 'flakyFailure',
                                'rerunError', 'rerunFailure'} for node in suite.iter())):
        raise ValueError('Incomplete or unsuccessful device export contracts')
    return dict(routes=sorted(EXPORT_ROUTES), tests=len(cases), sha256=hashlib.sha256(data).hexdigest())


ACTIVE_SUITES = ['business', 'media', 'cloud', 'onvif-repro']
RETIRED_LAB_SUITES = ['core', 'gb', 'onvif', 'settings']


def summarize(out, revision, digest):
    main, *extensions = [json.loads((out / group / 'summary.json').read_bytes())
                         for group in ('main', 'map', 'edge')]
    repro = main.get('results', {}).get('onvif-repro', {})
    if not (main.get('selected') == ACTIVE_SUITES and main['passed'] and main['commit'] == revision
            and main['jarSHA256'] == digest and main['totals'] == dict(
                groupCount=12, requests=221, assertions=692, failures=0, failedSteps=0)
            and repro.get('passed') and repro.get('requests') == 15 and repro.get('assertions') == 46):
        raise ValueError('Main batch did not pass in full')
    totals = dict(scenarios=12, requests=221, assertions=692)
    for batch, expected in zip(extensions, [(4, 79, 211), (2, 25, 78)]):
        counts = (len(batch['groups']), batch['requests'], batch['assertions'])
        if (counts != expected or batch['source'] != revision or batch['artifact'] != digest
                or batch['failedAssertions'] or batch['failedSteps'] or not batch['providerLedgerExact']):
            raise ValueError('Extension failed or differs from the candidate')
        for key, count in zip(totals, counts):
            totals[key] += count
    return dict(commit=revision, jarSHA256=digest, **totals, failures=0,
                activeSuites=ACTIVE_SUITES, retiredLabSuites=RETIRED_LAB_SUITES)


def verify_routes(out, runtime, probes, revision, digest, snapshot):
    work = out / 'main/work'
    inventory = json.loads((out / 'routes.json').read_bytes())
    cloud = json.loads((work / 'cloud/evidence/summary.json').read_bytes())
    optional = set(cloud['verifiedOptionalRoutes'])
    extension_routes = set()
    for name in ('map', 'edge'):
        rows = json.loads((out / name / 'summary.json').read_bytes())['routes']
        if not rows or any(not value['steps'] or value['failedSteps'] for value in rows.values()):
            raise ValueError('Extension route evidence incomplete or failed')
        extension_routes.update(rows)
    expected = json.loads((ROOT / 'voglander-web/src/test/resources/runtime-routes-v1.json').read_bytes())
    if (len(runtime) != 437 or inventory.get('distinct') != 437
            or len(probes) != 31 or probes != expected['routes']
            or not optional or not extension_routes
            or not (set(probes) | optional | extension_routes | EXPORT_ROUTES) <= runtime
            or extension_routes & (set(probes) | EXPORT_ROUTES)):
        raise ValueError('Scenario coverage differs from registered routes')
    evidence = verify_exports(revision, digest, snapshot)
    return len(runtime), evidence


if __name__ == '__main__':
    revision, digest = os.environ['TESTED_COMMIT'], os.environ['VGL_SHA']
    if sys.argv[1:] == ['--capture-exports']:
        print(snapshot_exports(revision, digest, time.time_ns())[1])
        sys.exit(0)
    path = Path(sys.argv[1])
    result = summarize(path, revision, digest)
    registered = json.loads((HERE / 'runtime.json').read_bytes())['routes']
    probes = json.loads((WEB / 'target/runtime-routes-v1.json').read_bytes())['routes']
    result['coveredRoutes'], result['deviceExportContract'] = verify_routes(
        path, set(registered), probes, result['commit'], result['jarSHA256'], os.environ['VGL_EXPORT_SNAPSHOT'])
    (path / 'summary.json').write_text(json.dumps(result, indent=2) + '\n')
    print(result)
