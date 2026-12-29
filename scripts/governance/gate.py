"""Run from the repository root. No command updates a checked-in snapshot."""
import argparse
import hashlib
import json
import os
from pathlib import Path
import re
import subprocess
import sys
import tempfile
import time
from urllib.parse import unquote
from xml.etree import ElementTree as ET

HERE = Path('scripts/governance')
SOURCE = HERE / 'source-debt.json'
ARCH = HERE / 'architecture/debt.json'
API = HERE / 'api/baseline.json'
ROOT = Path('.')
TARGET = Path('voglander-web/target')
START = '75f4d6ee1cac6efaf27f58b8322c581a771a88ba'
EDGES = {
    'common': '', 'client': 'common', 'repository': 'common client', 'manager': 'repository',
    'integration': 'common client manager', 'service': 'common client manager integration',
    'web': 'integration service', 'test': 'web',
    'coverage-report': 'common client repository manager integration service web',
}
RULES = {
    'SPI-01': ('V21', '以注册关系和协议路由判断归属'),
    'ASYNC-01': ('V33', '核对有界队列、取消和关停'),
    'TEST-01': ('V33', '断言可观察终态，按实际方法对账'),
    'ERR-01': ('V24', '保留原协议并避免返回原始异常消息'),
    'CFG-01': ('V60', '实验功能须显式启用'),
    'CODE-01': ('V50', '恢复规范包或核实测试桥接需求'),
    'TX-01': ('V06', '在写入前验证有效筛选条件'),
}


def require(condition, error):
    if not condition:
        raise ValueError(error)


def run(*args, **kwargs):
    print('+', *args, flush=True)
    subprocess.run(args, check=True, **kwargs)


def git(*args):
    return subprocess.check_output(['git', *args], text=True).rstrip('\n')


def unique(pairs):
    require(len(pairs) == len(dict(pairs)), 'duplicate JSON key')
    return dict(pairs)


def read(path):
    require(path.is_file() and not path.is_symlink(), f'missing regular file {path}')
    return json.loads(path.read_text(), object_pairs_hook=unique)


def index(rows):
    require(isinstance(rows, list), 'expected list')
    result = {}
    for row in rows:
        key = row['fingerprint']
        require(key and key not in result and type(row['count']) is int and row['count'] > 0,
                f'duplicate fingerprint or invalid count {key}')
        result[key] = row
    return result


def compare(before, after):
    old, new = index(before), index(after)
    errors = []
    for key, row in new.items():
        if key not in old or row['count'] > old[key]['count'] or dict(row, count=old[key]['count']) != old[key]:
            errors.append(f'新增、迁移或扩大 {row}')
    require(not errors, '\n'.join(errors))
    return [row for key, row in old.items() if key not in new or row['count'] > new[key]['count']]


def poms(root):
    expected = {'voglander-' + m for m in EDGES}
    paths = {root / m / 'pom.xml' for m in expected} | {root / 'pom.xml'}
    found = {p for p in root.rglob('pom.xml') if not set(p.relative_to(root).parts) & {'.git','target','node_modules'}}
    require(paths == found, f'[ARC-01] unreviewed or missing POM {paths ^ found}')
    for path in sorted(paths):
        tree = ET.parse(path).getroot()
        for node in tree.iter():
            node.tag = node.tag.split('}')[-1]
        modules = [x.text.strip() for x in tree.findall('.//modules/module')]
        module = path.parent.name if path.parent != root else ''
        if not module:
            require(sorted(modules) == sorted(expected), '[ARC-01] root module list changed')
        else:
            require(tree.findtext('artifactId') == module and not modules, f'[ARC-01] {path} unexpected module')
        allowed = EDGES.get(module.removeprefix('voglander-'), '').split()
        for dep in tree.findall('./dependencies/dependency') + tree.findall('./profiles/profile/dependencies/dependency'):
            target = dep.findtext('artifactId').strip()
            scope = dep.findtext('scope', 'compile').strip()
            if scope == 'test':
                continue
            require('$' not in target and (not target.startswith('voglander-')
                    or target.removeprefix('voglander-') in allowed),
                    f'[ARC-01] {path} -> {target} ({scope}) V35 docs/architecture/boundaries.md')
    require(not list((root / 'voglander-coverage-report/src/main').rglob('*.java')),
            '[ARC-01] V61 coverage aggregation cannot contain production code')


def links(files):
    failures = []
    checked = 0
    for path in files:
        text = re.sub(r'```.*?```', '', path.read_text(), flags=re.S)
        for url in re.findall(r'\]\(([^)\s]+)\)', text):
            if re.match(r'[a-zA-Z][\w+.-]*:', url):
                continue
            checked += 1
            name, _, anchor = unquote(url).partition('#')
            dest = path.parent / name if name else path
            ok = dest.exists()
            if ok and anchor and dest.is_file():
                body = dest.read_text()
                if re.fullmatch('L[0-9]+(-L[0-9]+)?', anchor):
                    ok = all(0 < int(n) <= len(body.splitlines()) for n in re.findall('[0-9]+', anchor))
                elif dest.suffix == '.md':
                    titles = re.findall(r'^#+ +(.+)$', body, re.M)
                    ok = anchor in {re.sub(r'[^\w -]', '', h.lower()).replace(' ', '-') for h in titles}
            if not ok:
                failures.append(f'[CODE-01] V50 {path} -> {url}')
    require(checked and not failures, '\n'.join(failures) or '[CODE-01] empty link scan')
    print('CODE-01 links', checked)


def source_scan(root):
    files = sorted(p.relative_to(root).as_posix() for scope in ('main','test')
                   for p in root.glob(f'*/src/{scope}/java/**/*.java'))
    require(files, '[ARC-01] empty Java scan')
    output = subprocess.check_output(['java', HERE / 'Facts.java', root], text=True, input='\0'.join(files))
    rows = {}
    for line in output.splitlines():
        rule, path, owner, member, kind, expr = line.split('\t', 5)
        key = hashlib.sha256(line.encode()).hexdigest()
        audit, fix = RULES[rule]
        if rule == 'SPI-01' and 'DeviceController.java' not in path:
            audit = 'P3-S1'
        if 'ControllerExceptionLogAspect' in path:
            audit = 'P3-S2'
        if 'DeviceManagerLivenessTest' in path:
            audit = 'P3-S3'
        if kind == 'package':
            audit = 'P3-E1'
            owner = owner + '.' + Path(path).stem
            member = 'package declaration'
        row = rows.setdefault(key, dict(rule=rule, module=path.split('/')[0], path=path, owner=owner,
            member=member, kind=kind, target=expr[:140], fingerprint=key, count=0,
            audit=audit, reason=kind, batch='B3', exit=fix))
        row['count'] += 1
    return list(rows.values())


def sources(files):
    rows = source_scan(ROOT)
    candidates = [r for r in rows if r['rule'] in ('ASYNC-01', 'TX-01')
                  or r['kind'] == 'duplicate body review'
                  or r['kind'] == 'onvif- prefix' and not re.search(
                      r'(?:[Dd]evice(?:Id)?(?:\(\))?)\.startsWith', r['target'])
                  or r['kind'] == 'test filename' and r['path'] not in files]
    actual = [r for r in rows if r not in candidates]
    exceptions = read(HERE / 'exceptions.json')
    for x in exceptions['source']:
        require(x['fact'] in actual and x['reason'] and x['recheck'], 'recheck expired exception: ' + str(x))
        actual.remove(x['fact'])
    for item in actual:
        item['ownerTeam'] = item['module']
    TARGET.mkdir(exist_ok=True, parents=True)
    (TARGET / 'review-candidates.json').write_text(json.dumps(candidates, ensure_ascii=False, indent=2))
    (TARGET / 'source-scan.json').write_text(json.dumps(actual, ensure_ascii=False, indent=2))
    print('AST 待复核', len(candidates), TARGET / 'review-candidates.json')
    removed = compare(read(SOURCE), actual)
    require(not removed, f'基线须清退 {removed}')
    print('历史条目与本轮源码扫描一致')
    print('Source fingerprints:', len(actual))



BEHAVIOR = {
    'templates': {
        'DeviceManagerTemplateTest$Add': 'should_save_and_return_id should_throw_when_required_field_missing should_throw_on_duplicate_device_id',
        'DeviceManagerTemplateTest$Update': 'should_update_only_specified_fields',
        'DeviceManagerTemplateTest$Get': 'should_get_by_device_id should_return_null_when_not_found',
        'DeviceManagerTemplateTest$GetPage': 'should_order_by_create_time_desc',
        'DeviceManagerTemplateTest$Delete': 'should_delete_record',
    },
    'media': {'MediaPlayServiceCloseStreamTest': 'closeStream_realClose closeStream_lockHeld_skipsAllTeardown',
              'MediaPlayServiceReuseVerifyTest': 'reuse_verifyEnabled_deadStream_fallsThroughToRebuild recoveryWhenMediaNodeCannotConfirmStatusDoesNotReuseOrClose',
              'Gb28181MediaProtocolHandlerTest': 'establish_opensRtpAndInvites establish_openRtpFails_returnsFailure terminate_closesRtpAndByes',
              'OnvifRegistryDeleteTest': 'deletesOnlyTargetTrustAndPreservesOrphansEvenOnMissingCamera trustWriteFailureRollsBackCameraAndDevice'},
    'async': {'ShardDispatcherFifoTest': 'same_device_id_should_be_strictly_fifo shutdown_should_be_graceful',
              'BusinessTaskCancellationReconcilerTest': 'abandonsFutureRunsButWaitsForAnInFlightClaim'},
    'redis': {'MediaPlayServiceIntegrationTest': 'testStartLive_FirstPlay_CreatesActiveSession testStopLive_DecrementsRefCount',
              'CatalogBatchTransactionTest': 'insertFailureRollsBackEarlierUpdate outerTransactionRollsBackOnInsertFailure mixedBatchCommitsBothChanges outerTransactionKeepsLockUntilCompletion',
              'MediaNodeCacheIntegrationTest': 'testSetAndGet testDelete'},
    'lifecycle': {'LifecycleEvidenceTest': 'stopWithoutRemoteConfirmation statusChangeWithMissingNode deletionPredicate explicitLabSwitch'},
    'api': {'ApiContractTest': 'inventoryAndCompare shapeDoesNotDependOnJavaIdentity responseEntityAjaxResultResolutionIsOrderIndependent', 'ApiRuntimeProbeTest': 'replay'},
    'architecture': {
        'BoundaryArchitectureTest': 'compiledProductionBoundaries multisetIsMonotone mapperJdbcReferenceAndImplicitPredicate distinguishWiringAndCalls serviceBypassAndReverseDependencies',
        'TaskContractDependencyArchitectureTest': 'clientModuleDependsOnlyOnCommon taskContractsContainNoUpwardOrDomainHandlerReferences architectureDocumentsBusinessTaskPlacement',
        'TechnicalSchedulerArchitectureTest': 'scheduledComponentsMustBeExplicitlyClassifiedOutsideBusinessTaskScope technicalSchedulersRemainEnabledIndependentlyOfBusinessTaskEngine monitoringHasOneMaintenanceTriggerPerOperation'},
}


def selectors(groups):
    tests = Path('voglander-web/src/test/java')
    methods = []
    for group in groups:
        for name, names in BEHAVIOR[group].items():
            outer, _, nested = name.partition('$')
            file, = tests.rglob(outer + '.java')
            fqcn = '.'.join(file.relative_to(tests).with_suffix('').parts)
            if nested:
                fqcn += '$' + nested
            methods.extend(fqcn + '#' + method for method in names.split())
    require(methods, '[TEST-01] empty selection')
    return methods


def junit(*groups, reuse=False, strict=False):
    sys.path.insert(0, str(Path('scripts/backend-regression').resolve()))
    import focused
    methods = selectors(groups)
    reports = [focused.REPORTS / ('TEST-' + name + '.xml')
               for name in sorted({m.split('#')[0] for m in methods})]
    require(not focused.REPORTS.is_symlink(), '[TEST-01] unsafe reports')
    started = int(os.environ['GOV_STARTED_NS']) if reuse else time.time_ns()
    if not reuse:
        for report in reports:
            report.unlink(missing_ok=True)
        with tempfile.TemporaryDirectory() as tmp, focused.fixture(
                'redis' if 'redis' in groups else 'default') as (flags, env):
            if 'redis' in groups or 'templates' in groups:
                prefix = '-Dspring.datasource.dynamic.datasource.master.'
                flags.extend([prefix + 'url=jdbc:sqlite:' + tmp + '/isolated.db?busy_timeout=10000',
                              prefix + 'driver-class-name=org.sqlite.JDBC'])
            selection = 'DeviceManagerTemplateTest' if groups == ('templates',) else ','.join(methods)
            run(*focused.MAVEN_TEST, '-Dtest=' + selection,
                *flags, '-Dgovernance.lifecycle.strict=' + str(strict).lower(), 'test', env=os.environ | env)
    original = focused.REPORTS
    try:
        with tempfile.TemporaryDirectory() as tmp:
            focused.REPORTS = Path(tmp)
            for report in reports:
                require(not report.is_symlink() and report.stat().st_mtime_ns >= started,
                        f'[TEST-01] symlink or stale report {report}')
                (Path(tmp) / report.name).write_bytes(report.read_bytes())
            focused.verify(methods)
    finally:
        focused.REPORTS = original
    print('[TEST-01] verified', len(methods), 'methods', groups)


def changes(base):
    files = set()
    for lines in [git('diff', '--no-renames', '--name-only', '-z', base, '--'),
                  git('ls-files', '-z', '--others', '--exclude-standard')]:
        files.update(filter(None, lines.split('\0')))
    return files


def guard(base, files):
    # Run this function from the merge base in CI as well as in the candidate.
    require(re.fullmatch('[0-9a-f]{40}', base), 'invalid base commit')
    tracked = set(git('ls-tree', '-r', '--name-only', base, '--', str(HERE)).splitlines())
    production = {f for f in files if '/src/main/' in f or f.startswith('sql/')}
    policies = {f for f in files if (f.startswith('scripts/governance/') or f in {
                    '.github/workflows/backend-regression.yml', '.github/workflows/maven-build.yml',
                    'generate-coverage-report.sh',
                    'scripts/backend-regression/scope.py', 'scripts/backend-regression/focused.py',
                    'scripts/backend-regression/coverage.py', 'scripts/backend-regression/test_scope.py',
                    'scripts/backend-regression/prepare_sip.py', 'scripts/backend-regression/inventory.py',
                    'scripts/backend-regression/summary.py', 'scripts/backend-regression/test_gates.py'}
                or '/architecture/' in f and '/src/test/' in f
                or '/governance/' in f and '/src/test/' in f
                or f.endswith(('SqliteProtectionTest.java','LockProtectionTest.java')))}
    policies -= set(map(str, (SOURCE, ARCH, API)))
    if tracked:
        production.update(f for f in files if f.endswith('pom.xml') or f.startswith('.mvn/'))
    if policies:
        print('[FLOW-01] independent checker review:', sorted(policies))
        require(not production, '[FLOW-01] do not mix checker edits with production changes')
    for path in (SOURCE, ARCH, API, HERE / 'exceptions.json', HERE / 'api/runtime-digests.json'):
        current = read(path)
        if not tracked:
            require(not production and git('rev-parse', base) == START,
                    'bootstrap only on reviewed original commit without production edits')
            continue
        require(str(path) in tracked, f'missing trusted baseline {path}')
        previous = json.loads(git('show', f'{base}:{path}'), object_pairs_hook=unique)
        if path in (ARCH, SOURCE):
            for row in compare(previous, current):
                print('清退', row['fingerprint'])
        if path.name in ('exceptions.json', 'runtime-digests.json'):
            require(previous == current, 'exception or runtime digest change needs separate governance review')
    for f in sorted(files):
        if f.endswith('.java') and Path(f).exists():
            require(Path(f).resolve() == Path.cwd() / f, f'[ARC-01] symlink source {f}')
        if f.endswith('.java') and '/src/test/' in f and Path(f).exists():
            if not git('ls-tree', base, '--', f):
                require(f.startswith('voglander-web/src/test/java/io/github/lunasaw/voglander/'),
                        f'[TEST-01] V48 misplaced test {f}')
        if f.endswith('.java') and '/src/main/' in f:
            require(re.fullmatch(r'voglander-[\w-]+/src/main/java/.+\.java', f) and
                    f.split('/')[0][10:] in EDGES and f.split('/')[0] not in
                    ('voglander-coverage-report','voglander-test'), f'[ARC-01] unscanned production path {f}')


def evidence(path, sha):
    record = read(path)
    require(record['sha'] == sha and re.fullmatch('[0-9a-f]{40}', sha), '[FLOW-01] wrong candidate')
    for key in ('developer', 'qa', 'checkRecord', 'qaRecord', 'scope', 'executor'):
        require(isinstance(record[key], str) and record[key].strip(), f'[FLOW-01] missing {key}')
    require(record['developer'].strip().casefold() != record['qa'].strip().casefold(),
            '[FLOW-01] independent QA required')
    require(record['result'] == 'passed' and record['qaSha'] == sha, '[FLOW-01] QA mismatch')
    require(isinstance(record['apiAffected'], bool), '[FLOW-01] API scope unknown')
    if record['apiAffected']:
        require(record['scenarios'], '[FLOW-01] missing Apifox evidence')
        for item in record['scenarios']:
            require(all(item[k] for k in ('project','branch','endpoint','case','scenario','version')),
                    '[FLOW-01] incomplete Apifox source')
            a, b = (path.parent / item[k] for k in ('frontend', 'backend'))
            require(not a.samefile(b) and a.stat().st_size and
                    hashlib.sha256(a.read_bytes()).hexdigest() == item['sha256'] ==
                    hashlib.sha256(b.read_bytes()).hexdigest(), '[FLOW-01] Apifox bytes mismatch')
    print('FLOW-01 metadata consistent. Review signers and actual observations independently.')


def docs():
    files = [Path('AGENTS.md'), Path('CLAUDE.md'), *Path('docs/development').rglob('*.md'),
             *Path('docs/architecture').glob('*.md')]
    skills = sorted(Path('.agents/skills').rglob('*.md'))
    for path in skills:
        require(path.is_file() and path.resolve() == Path.cwd() / path,
                f'[CODE-01] invalid skill path {path}')
    files.extend(skills)
    for f in ['gates','api-rules','data-rules','references','workflow','audit-map','governance-review']:
        require(Path(f'docs/development/{f}.md') in files, f'[CODE-01] missing {f}')
    links(files)


def script(name, *args):
    run(sys.executable, '-B', HERE / name, *args)


def selftest():
    script('test_gate.py', '-v')
    script('data/check.py', 'selftest')
    script('api/check.py', 'selftest')
    run(sys.executable, '-B', 'scripts/backend-regression/test_scope.py', '-v')


def verify_reports(record, head, clean):
    selection = read(record)
    require(selection['sha'] == head and selection['tests'] and selection['startedNs'] > 0
            and clean, '[TEST-01] stale candidate or missing selection')
    sys.path.insert(0, str(Path('scripts/backend-regression').resolve()))
    import focused
    require(isinstance(selection['tests'], dict) and all(
        type(count) is int and count > 0 for count in selection['tests'].values()),
        '[TEST-01] invalid expected counts')
    directory = Path(selection['reports'])
    reports = list(directory.glob('TEST-*.xml'))
    require(reports and not directory.is_symlink() and all(
        f.is_file() and not f.is_symlink() and f.stat().st_mtime_ns >= selection['startedNs']
        for f in reports), '[TEST-01] missing or stale reports')
    original = focused.REPORTS
    try:
        focused.REPORTS = directory
        return focused.verify(selection['tests'])
    finally:
        focused.REPORTS = original


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument('mode', choices=['quick','full','baseline','cleared','api','docs','selftest',
        'reports','guard','ci','evidence','sqlite','locks','locks-strict','release','media','async','redis','templates','static','lifecycle','lifecycle-strict'])
    parser.add_argument('--base', default='HEAD', help='PR merge base or pre-push commit')
    parser.add_argument('--scope', choices=('full','focused','docs','assets','policy'))
    parser.add_argument('--record', type=Path)
    args = parser.parse_args()
    mode = args.mode
    base = git('rev-parse', '--verify', '--end-of-options', args.base + '^{commit}')
    head = git('rev-parse', 'HEAD')
    print('base', base, 'HEAD', head, flush=True, file=sys.stderr)
    if mode == 'baseline':
        for row in read(SOURCE) + read(ARCH):
            print(json.dumps(row, ensure_ascii=False))
        return
    if mode == 'docs':
        return docs()
    if mode == 'reports':
        require(args.record, '[TEST-01] pass --record <validated selection>')
        return verify_reports(args.record, head, not changes(head))
    if mode == 'evidence':
        require(args.record and not changes(head), '[FLOW-01] require private record and clean checkout')
        return evidence(args.record, head)
    if mode == 'selftest':
        return selftest()
    if mode in ('locks','locks-strict','sqlite','release'):
        return script('data/check.py', mode)
    if mode in ('lifecycle','lifecycle-strict'):
        return junit('lifecycle', strict=mode.endswith('strict'))
    if mode in ('media','async','redis','templates'):
        return junit(mode)
    files = changes(base)
    if mode == 'ci':
        require(args.scope, '[FLOW-01] missing backend selection mode')
    guard(base, files)
    if mode == 'guard':
        return
    docs()
    if mode in ('quick','ci') and files and all(f.endswith('.md') for f in files):
        return
    poms(ROOT)
    new_files = files - set(git('ls-tree', '-r', '--name-only', '-z', base).split('\0'))
    sources(new_files)
    if mode == 'static':
        script('data/check.py', 'scan', '--base', base)
        return
    if mode == 'ci' and any(f.startswith(('scripts/governance/', '.github/workflows/'))
                            or '/governance/' in f or '/architecture/' in f for f in files):
        selftest()
    if mode in ('quick','ci') and files and not any(
            f.endswith(('.java','.xml','.sql','.yaml','.yml','.properties','.class'))
            or f.startswith('scripts/governance/') for f in files):
        script('data/check.py', 'scan', '--base', base)
        return
    if mode == 'ci' and args.scope == 'full':
        junit('architecture','api','lifecycle', reuse=True)
    elif mode == 'api':
        junit('api')
    else:
        extra = ['lifecycle'] if mode in ('full','cleared') or any(
            f.endswith(('LabMediaPushService.java', 'PushProxyBizServiceImpl.java',
                        'MediaNodeManager.java','LifecycleEvidenceTest.java')) for f in files) else []
        junit('architecture','api', *extra)
    if git('ls-tree', base, '--', str(API)):
        script('api/check.py', 'protect', base, '--register')
    script('data/check.py', 'scan', '--base', base, '--packaged')
    if mode == 'ci':
        if args.scope == 'full' and any(f.endswith(('/DeviceManager.java','/DeviceManagerTemplateTest.java')) for f in files):
            junit('templates', reuse=True)
        if any(f.endswith(('.sql','SqliteSchemaInitializer.java','SqliteProtectionTest.java'))
               or f.startswith('scripts/governance/data/') for f in files):
            script('data/check.py', 'sqlite')
        if any(f.endswith(('RedisLockUtil.java','UserManager.java','RoleManager.java','LockProtectionTest.java'))
               or f.startswith('scripts/governance/data/') for f in files):
            script('data/check.py', 'locks')


if __name__ == '__main__':
    try:
        main()
    except (OSError, ValueError, KeyError, subprocess.CalledProcessError, ET.ParseError) as error:
        sys.exit(f'{error}\nSee docs/development/gates.md and docs/development/references.md. '
                 'Reproduce: python3 -B scripts/governance/gate.py full')
