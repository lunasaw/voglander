"""Execute the validated selection on a disposable runner. No shell evaluation."""
import contextlib
import importlib.util
import os
from pathlib import Path
import re
import secrets
import subprocess
import sys
import tempfile
import time
import unittest
import xml.etree.ElementTree as ET

REPORTS = Path('voglander-web/target/surefire-reports')
# Keep the embedded binary checksum gate and put fresh reports where the
# selectors and full-build verification both expect them.
MAVEN_TEST = ('mvn', '-B', '-ntp', '-Pembedded-zlm', '-Dweb.build.directory=target',
              '-pl', 'voglander-web', '-am',
              '-Djacoco.skip=true', '-Dsurefire.failIfNoSpecifiedTests=false')
# Surefire reports an ordinary @TempDir Path test as name(Path), without an
# invocation index. Other parameter signatures still require a numbered case.
CASE_NAME = re.compile(r'(\w+)(?:\(Path\)|(?:\([^()]*\))?\[(\d+)\])?')


@contextlib.contextmanager
def fixture(kind):
    if kind == 'default':
        yield [], {}
        return
    # Matching the integration tests' loopback probes requires these ports on
    # the fresh hosted VM. A bind failure must stop before accessing a service.
    environment = {}
    service_env = {}
    if kind == 'redis':
        port = 6379
        image = ['redis:7.2.11-alpine', 'redis-server', '--save', '', '--appendonly', 'no']
        probe = ['redis-cli', 'ping']
        flags = ['-Dvoglander.test.mock-redis=false', '-Dspring.data.redis.host=127.0.0.1',
                 '-Dspring.data.redis.port=6379', '-Dspring.data.redis.database=15']
    elif kind in ('postgres', 'postgres-regional'):
        port = 5432
        password = secrets.token_hex(32)
        service_env['POSTGRES_PASSWORD'] = password
        environment['SPRING_DATASOURCE_DYNAMIC_DATASOURCE_MASTER_PASSWORD'] = password
        image = ['-e', 'POSTGRES_DB=voglander', '-e', 'POSTGRES_PASSWORD',
                 '-e', 'POSTGRES_INITDB_ARGS=--auth-host=scram-sha-256', 'postgres:16']
        probe = ['pg_isready', '-h', '127.0.0.1', '-U', 'postgres', '-d', 'voglander']
        prefix = '-Dspring.datasource.dynamic.datasource.master.'
        flags = [prefix + 'driver-class-name=org.postgresql.Driver',
                 prefix + 'url=jdbc:postgresql://127.0.0.1:5432/voglander',
                 prefix + 'username=postgres']
    else:
        raise ValueError('unsupported fixture')
    container = subprocess.check_output(
        ['docker', 'run', '-d', '--rm', '-p', f'127.0.0.1:{port}:{port}', *image],
        env=os.environ | service_env, text=True).strip()
    try:
        for _ in range(60):
            if subprocess.run(['docker', 'exec', container, *probe], stdout=subprocess.DEVNULL).returncode == 0:
                break
            time.sleep(1)
        else:
            raise RuntimeError('fixture did not become ready')
        if kind.startswith('postgres'):
            scripts = ['sql/voglander-postgresql.sql']
            if kind == 'postgres-regional':
                scripts.append('sql/migrations/1.0.13-regional-media.sql')
            for script in scripts:
                subprocess.run(['docker', 'exec', '-i', container, 'psql', '-X', '-v', 'ON_ERROR_STOP=1',
                                '-U', 'postgres', '-d', 'voglander'], input=Path(script).read_bytes(),
                               stdout=subprocess.DEVNULL, check=True)
        yield flags, environment
    finally:
        subprocess.run(['docker', 'rm', '-fv', container], check=True)


def offline(issue, methods):
    # No arbitrary dotted imports, discovery hooks or command-line options.
    name = 'test_issue_' + issue
    spec = importlib.util.spec_from_file_location(name, f'scripts/backend-regression/{name}.py')
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    suite = unittest.TestSuite()
    for target in methods:
        cls_name, method = target.split('.')
        cls = vars(module).get(cls_name)
        if not (isinstance(cls, type) and issubclass(cls, unittest.TestCase) and cls.__module__ == name
                and callable(vars(cls).get(method))):
            raise ValueError('missing offline test ' + target)
        suite.addTest(cls(method))
    result = unittest.TextTestRunner(verbosity=2).run(suite)
    if (result.testsRun != len(methods) or result.skipped or result.expectedFailures or not result.wasSuccessful()):
        raise ValueError('incomplete or failing offline checks')
    print(f'Issue {issue}: {result.testsRun} offline asset checks only. Business acceptance pending.')


def verify(methods):
    expected = methods if isinstance(methods, dict) else dict.fromkeys(methods)
    actual = {}
    total = 0
    for report in REPORTS.glob('TEST-*.xml'):
        suite = ET.parse(report).getroot()
        cases = suite.findall('testcase')
        counts = {k: int(suite.attrib[k]) for k in ('tests', 'skipped', 'failures', 'errors')}
        if (suite.tag != 'testsuite' or not cases or counts['tests'] != len(cases)
                or any(counts[k] for k in ('skipped', 'failures', 'errors'))):
            print('Rejected Surefire report:', counts)
            raise ValueError('invalid or unsuccessful Surefire suite')
        for case in cases:
            if any(case.find(tag) is not None for tag in ('skipped', 'failure', 'error')):
                raise ValueError('skipped or failing test case')
            method = CASE_NAME.fullmatch(case.attrib['name'])
            if not method:
                raise ValueError('unrecognized Surefire case name')
            target = case.attrib['classname'] + '#' + method[1]
            index = int(method[2]) if method[2] else None
            seen = actual.setdefault(target, set())
            if index in seen:
                raise ValueError('duplicate Surefire case')
            seen.add(index)
            total += 1
    if not methods or actual.keys() != expected.keys():
        raise ValueError(f'Surefire selection mismatch: missing {sorted(expected.keys() - actual.keys())}, '
                         f'{len(actual.keys() - expected.keys())} unexpected')
    for target, count in expected.items():
        seen = actual[target]
        if seen == {None} and count in (None, 1):
            continue
        if count is None or len(seen) != count or None in seen or min(seen) != 1 or max(seen) != count:
            raise ValueError(f'Check counts for {target}: expected {count or 1}, observed {len(seen)}')
    print(f'Surefire: {len(actual)} methods, {total} tests passed, 0 skipped, 0 failures, 0 errors')


# Prefer explicit Maven failures over their symptoms, regardless of log order.
# Never include a captured message, coordinate, URL or command in diagnostics.
STAGES = {
    'launch': rb'java_home environment variable is not defined correctly',
    'model': rb'non-(?:resolvable|parseable|readable) .*pom|malformed pom|projectbuildingexception',
    'plugins': rb'pluginresolutionexception|plugin .* or one of its dependencies could not be resolved',
    'dependencies': rb'could not resolve dependencies|failed to collect dependencies|dependencyresolutionexception',
    'test-compile': rb'maven-compiler-plugin:[^:\s]+:testcompile\b',
    'compile': rb'maven-compiler-plugin:[^:\s]+:compile\b|compilation (?:error|failure)',
    'surefire': rb'maven-surefire-plugin:[^:\s]+:test\b|forked (?:vm|process)|there are test failures',
    'artifact-resolution': rb'could not (?:transfer|find) artifact|failed to read artifact descriptor',
}
REASONS = {
    'runtime': rb'java_home environment variable is not defined correctly',
    'test-failure': rb'there are test failures',
    'offline': rb'offline mode',
    'rate-limit': rb'status code:?\s*429\b',
    'access-denied': rb'status code:?\s*40[13]\b',
    'timeout': rb'timed out|timeoutexception',
    'tls': rb'pkix path|sslhandshakeexception',
    'not-found': rb'could not find artifact',
    'transfer': rb'could not transfer artifact',
    'compilation': rb'compilation (?:error|failure)',
    'fork': rb'forked (?:vm|process)',
    'no-tests': rb'no tests (?:matching|were executed)',
}
METRICS = re.compile(rb'Tests run: (\d{1,7}), Failures: (\d{1,7}), Errors: (\d{1,7}), Skipped: (\d{1,7})\b')


def report_maven_failure(log, code):
    log.seek(0)
    matches = set()
    for raw in log:
        line = re.sub(rb'\x1b\[[0-9;]*m', b'', raw).strip()
        metrics = METRICS.search(line)
        if metrics:
            tests, failures, errors, skipped = map(int, metrics.groups())
            print(f'Tests run: {tests}, Failures: {failures}, Errors: {errors}, Skipped: {skipped}')
            if failures or errors:
                matches.update(('surefire', 'test-failure'))
        if line.startswith((b'[ERROR]', b'[FATAL]', b'COMPILATION ERROR', b'The JAVA_HOME ')):
            line = line.lower()
            for patterns in (STAGES, REASONS):
                matches.update(name for name, pattern in patterns.items() if re.search(pattern, line))
    stage = next((name for name in STAGES if name in matches), 'unknown')
    reason = next((name for name in REASONS if name in matches), 'unknown')
    print(f'Maven failure: stage={stage} reason={reason} exit={code}', flush=True)


def run(groups):
    if not groups:
        raise ValueError('empty selection')
    for kind, methods in groups.items():
        if not methods:
            raise ValueError('empty selection')
        if kind == 'policy':
            subprocess.run([sys.executable, '-B', 'scripts/backend-regression/test_scope.py', '-v'], check=True)
            continue
        if kind.startswith('assets:'):
            offline(kind.split(':')[1], methods)
            continue
        if REPORTS.exists() or REPORTS.is_symlink():
            raise ValueError('refusing stale Surefire reports')
        with fixture(kind) as (flags, environment), tempfile.TemporaryFile() as log:
            print(f'Running {kind}: {len(methods)} methods', flush=True)
            command = [*MAVEN_TEST, '-Dtest=' + ','.join(methods), *flags, 'test']
            try:
                subprocess.run(command, env=os.environ | environment, check=True,
                               stdout=log, stderr=subprocess.STDOUT)
            except subprocess.CalledProcessError as error:
                report_maven_failure(log, error.returncode)
                # A traceback would expose argv and runner paths.
                raise SystemExit(error.returncode) from None
            except OSError as error:
                reason = 'not-found' if isinstance(error, FileNotFoundError) else 'unavailable'
                print(f'Maven failure: stage=launch reason={reason}', flush=True)
                raise SystemExit(1) from None
            verify(methods)
            REPORTS.rename(REPORTS.with_name(f'surefire-reports-{kind}'))
