"""Plan checks for a checked-out dev candidate. Never interpret PR text or commands."""
import json
import os
from pathlib import Path
import re
import subprocess
import sys

POLICY = {
    '.github/workflows/backend-regression.yml', '.github/workflows/maven-build.yml',
    'scripts/backend-regression/scope.py', 'scripts/backend-regression/focused.py',
    'scripts/backend-regression/test_scope.py',
    # The independent Apifox contract workflow validates these exact artifacts.
    'scripts/backend-regression/shared_contract.py', 'scripts/backend-regression/test_shared_contract.py',
    'voglander-web/src/test/resources/apifox/shared/contract.json',
    'voglander-web/src/test/resources/apifox/shared/lock.json',
    # Exact governance assets run their own checks. Never absorb any Java business diff.
    'scripts/governance/gate.py', 'scripts/governance/test_gate.py', 'scripts/governance/Facts.java',
    'scripts/governance/source-debt.json', 'scripts/governance/exceptions.json',
    'scripts/governance/architecture/debt.json', 'scripts/governance/data/check.py',
    'scripts/governance/api/check.py', 'scripts/governance/api/replay.py',
    'scripts/governance/api/baseline.json', 'scripts/governance/api/runtime-digests.json',
}
SKILL_ENTRIES = {
    '.agents/skills/contract-collaboration/SKILL.md',
    '.agents/skills/voglander-workflow/SKILL.md',
}
SKILL_DOCS = SKILL_ENTRIES | {
    '.agents/skills/voglander-development/SKILL.md',
    '.agents/skills/voglander-development/references/e2e.md',
    '.agents/skills/voglander-development/references/gates.md',
    '.agents/skills/voglander-development/references/impact.md',
    '.agents/skills/voglander-development/references/onvif.md',
    '.agents/skills/voglander-development/references/operations.md',
    '.agents/skills/voglander-development/references/runbook.md',
    '.agents/skills/voglander-development/references/sip.md',
    '.agents/skills/voglander-api-contract/SKILL.md',
    '.agents/skills/voglander-governance/SKILL.md',
    '.agents/skills/voglander-debt/SKILL.md',
}
WORKFLOW = re.compile(r'\.github/workflows/[\w.-]+\.ya?ml')
MANIFEST = re.compile(r'\.github/backend-tests/([1-9][0-9]*)\.json')
DOC = re.compile(r'(?:deploy/single-site/VISION-RUNTIME|README|STARTUP|AGENTS|CLAUDE|(?:docs|api|scripts/backend-regression)/.+)\.md')
TEST_ROOT = 'voglander-web/src/test/java/'
JAVA = re.compile(r'(?:voglander-(?:web|common|manager|service|repository|integration|client)/src/main/java/'
                  r'|voglander-web/src/test/java/)(?:\w+/)*\w+\.java'
                  r'|voglander-repository/src/main/resources/mapper/(?:\w+/)*\w+Mapper\.xml')
ASSET = re.compile(r'scripts/backend-regression/(?:Dockerfile|[\w./-]+\.(?:py|sh|cjs|mjs|js|xml|csv|json|java))')
REVIEWED_ASSETS = frozenset((
    'generate-coverage-report.sh',
    'pom.xml', 'scripts/gb-local.py', 'scripts/build-gb-local.sh', 'scripts/test_gb_local.py',
    'deploy/single-site/Dockerfile',
    'deploy/single-site/zlm.ini',
    'deploy/single-site/zlm-entrypoint.sh',
    'deploy/acceptance-onebox/zlm.ini',
    'deploy/acceptance-onebox/zlm-entrypoint.sh',
    'sql/migration/mysql/1.0.9-durable-business-task-engine.sql',
    'sql/migration/mysql/1.0.10-menu-restructure.sql',
    'sql/migration/postgresql/1.0.9-durable-business-task-engine.sql',
    'sql/migration/postgresql/1.0.10-menu-restructure.sql',
    'sql/migration/sqlite/1.0.9-durable-business-task-engine.sql',
    'sql/migration/sqlite/1.0.10-menu-restructure.sql',
))
JUNIT = re.compile(r'io\.github\.lunasaw\.voglander\.(?:[A-Za-z_]\w*\.)*[A-Za-z_]\w*(?:Tests?|IT)#[A-Za-z_]\w*', re.ASCII)
OFFLINE = re.compile(r'[A-Za-z_]\w*\.test_\w+', re.ASCII)
FIXTURES = {'default', 'redis', 'postgres', 'postgres-regional'}


def require(condition, message):
    if not condition:
        raise ValueError(message)


def git(*args):
    return subprocess.check_output(['git', *args]).decode()


def unique_keys(pairs):
    require(len(dict(pairs)) == len(pairs), 'duplicate JSON key')
    return dict(pairs)


def strings(values):
    require(isinstance(values, list) and values and all(isinstance(v, str) and v for v in values)
            and len(set(values)) == len(values), 'expected a nonempty array of unique strings')
    return set(values)


def regular(name):
    path = Path(name)
    return path.is_file() and path.resolve() == Path.cwd() / path


def sip_version_only(base, head):
    """Allow exactly two matching release changes, no other byte of the root POM."""
    if not git('ls-tree', base, '--', 'pom.xml') or not git('ls-tree', head, '--', 'pom.xml'):
        return False
    before, after = (git('show', rev + ':pom.xml') for rev in (base, head))
    sdk = r'<gb28181-proxy\.version>([0-9]+\.[0-9]+\.[0-9]+)</gb28181-proxy\.version>'
    old, new = re.findall(sdk, before), re.findall(sdk, after)
    if len(old) != 1 or len(new) != 1 or old == new:
        return False
    for key in ('gb28181-proxy.version', 'sip-gateway.version'):
        tag = f'<{key}>{old[0]}</{key}>'
        if before.count(tag) != 1:
            return False
        before = before.replace(tag, f'<{key}>{new[0]}</{key}>')
    return before == after


def check_reviewed_text(revision, path):
    # Git's numstat can report text when a NUL occurs beyond its initial sample.
    blob = f'{revision}:{path}'
    with subprocess.Popen(['git', 'cat-file', 'blob', blob], stdout=subprocess.PIPE, encoding='utf-8') as proc:
        try:
            while chunk := proc.stdout.read(65536):
                require('\0' not in chunk, f'NUL in reviewed asset {blob}')
        except UnicodeDecodeError as error:
            raise ValueError(f'invalid UTF-8 in reviewed asset {blob}') from error
    require(proc.returncode == 0, f'cannot read reviewed asset {blob}')


def read_selection(name, data, changed_stats, groups):
    require(data.keys() <= {'reason', 'files', 'tests', 'fixture', 'assets', 'counts'}
            and isinstance(data.get('reason'), str) and data['reason'].strip(), 'invalid fields or missing reason')
    files = strings(data.get('files'))
    require(files <= changed_stats.keys(), 'manifest lists files outside the current non-documentation diff')
    java = {f for f in files if JAVA.fullmatch(f)}
    targets = set()
    if 'assets' in data:
        issue = MANIFEST.fullmatch(name)[1]
        script = f'scripts/backend-regression/test_issue_{issue}.py'
        methods = strings(data['assets'])
        require(script in files and regular(script) and all(OFFLINE.fullmatch(m) for m in methods),
                'assets require the changed test_issue_<id>.py and exact Class.test_method names')
        if files & REVIEWED_ASSETS:
            require(changed_stats[script], 'reviewed assets require test script content changes')
        groups['assets:' + issue] = sorted(methods)
    else:
        require(files == java, 'changed regression assets require offline checks')
    if 'tests' in data:
        methods = strings(data['tests'])
        require(java and all(JUNIT.fullmatch(m) for m in methods), 'use fully qualified Test#method selectors')
        targets = {TEST_ROOT + m.split('#')[0].replace('.', '/') + '.java' for m in methods}
        require(all(regular(t) for t in targets), 'missing test source')
        options = data.get('fixture', 'default')
        fixtures = strings([options] if isinstance(options, str) else options)
        require(fixtures <= FIXTURES, 'unsupported test fixture')
        counts = data.get('counts', {})
        require(isinstance(counts, dict) and counts.keys() <= methods
                and all(type(v) is int and v > 0 for v in counts.values()), 'invalid expected test counts')
        for kind in sorted(fixtures):
            group = groups.setdefault(kind, {})
            for method in sorted(methods):
                count = counts.get(method)
                require(method not in group or group[method] == count, 'conflicting expected counts')
                group[method] = count
    else:
        require('assets' in data and not {'fixture', 'counts'}.intersection(data)
                and all(f.startswith(TEST_ROOT) for f in java),
                'production changes require JUnit methods')
    # This hardware-only HTTP suite requires a live Apple MPS worker. Its paired MockMvc
    # contract must run in CI, where selecting the live method would produce a skipped test.
    mps = TEST_ROOT + 'io/github/lunasaw/voglander/service/task/VisionPipelineMpsChainTest.java'
    if mps in java and mps not in targets:
        contract = 'io.github.lunasaw.voglander.service.vision.runtime.VisionPipelineContractTest'
        require(regular(mps) and '@EnabledIfEnvironmentVariable(named = "VOG_TEST_MPS_CHAIN", matches = "true")'
                in Path(mps).read_text() and contract + '#administratorControlsAndReviewsAcrossOwners' in data.get('tests', [])
                and TEST_ROOT + contract.replace('.', '/') + '.java' in java,
                'MPS product checks require the matching administrator MockMvc test')
        targets.add(mps)
    for path in java:
        if path.startswith(TEST_ROOT) and (path.endswith(('Test.java', 'Tests.java'))
                                          or (path.endswith('IT.java') and 'assets' not in data)):
            require(path in targets, 'changed test class not selected')
    return files


def plan(event, base, head):
    require(event in ('pull_request', 'push') and
            all(re.fullmatch('[a-f0-9]{40}', sha) for sha in (base, head)), 'need exact event commits')
    require(git('rev-parse', 'HEAD').strip() == head, 'wrong checkout')
    git('diff', '--quiet', head, '--')
    if event == 'push' and base == '0' * 40:
        return 'full', {}  # new branch
    if event == 'pull_request':
        base = git('merge-base', base, head).strip()
    stats = {}
    for record in git('diff', '--no-renames', '--numstat', '-z', base, head).split('\0'):
        if record:
            added, removed, path = record.split('\t', 2)
            stats[path] = None if added == '-' else int(added) + int(removed)
    require(stats, 'empty change set')
    files = {p for p in stats if not DOC.fullmatch(p)}
    # Never subtract skills from a business diff. Only named entries can be added.
    guides = files & SKILL_DOCS
    policy_files = {f for f in files if f in POLICY or WORKFLOW.fullmatch(f)}
    if guides and files <= POLICY | SKILL_DOCS:
        modified = set(git('diff', '--no-renames', '--diff-filter=M', '--name-only', '-z',
                           base, head, '--', *sorted(guides)).split('\0'))
        for path in sorted(guides & SKILL_ENTRIES):
            entry = git('ls-tree', head, '--', path)
            require(entry.startswith('100644 blob '), f'expected non-executable skill guide: {path}')
            check_reviewed_text(head, path)
        require(guides - SKILL_ENTRIES <= modified
                and all(regular(p) and stats[p] is not None for p in guides),
                'project skill review requires existing regular Markdown files')
        git('diff', '--check', base, head)
        return 'policy', {}
    if not files or files <= policy_files:
        git('diff', '--check', base, head)
        return ('policy' if files else 'docs'), {}

    manifests = {f for f in files if MANIFEST.fullmatch(f)}
    require(all(not f.startswith('.github/backend-tests/') or f in manifests for f in files),
            'invalid manifest filename')
    changed = files - manifests - policy_files
    selections = {}
    for name in sorted(manifests):
        require(regular(name), 'missing or non-regular manifest')
        data = json.loads(Path(name).read_text(), object_pairs_hook=unique_keys)
        require(isinstance(data, dict), 'manifest must be an object')
        if data.get('full') is True:
            require(len(manifests) == 1 and data.keys() == {'full', 'files', 'reason'}
                    and isinstance(data['reason'], str) and data['reason'].strip()
                    and changed and strings(data['files']) == changed,
                    'explicit full regression requires an exact diff and reason')
            return 'full', {}
        selections[name] = data
    # Only bounded production changes qualify. Private acceptance assets are
    # compiled/checked separately and cannot replace a production JUnit selection.
    code = {f for f in changed if JAVA.fullmatch(f) and
            (not f.startswith(TEST_ROOT) or f.endswith(('Test.java', 'Tests.java')))}
    reviewed = changed & REVIEWED_ASSETS
    supported = all((f in reviewed or JAVA.fullmatch(f) or ASSET.fullmatch(f))
                    and stats[f] is not None for f in changed)
    sized = code | reviewed if supported else changed
    if len(sized) > 12 or sum(stats[f] or 0 for f in sized) > 1000:
        require(not manifests, 'broad change cannot use a focused manifest')
        return 'full', {}
    require(supported, 'unmapped small change: add a reviewed selector and related tests before running CI')
    if 'pom.xml' in reviewed:
        require(sip_version_only(base, head), 'unmapped root POM change beyond matching SIP release versions')
    if reviewed:
        # With renames off, each raw -z entry is a header and a path. M alone includes chmod.
        records = git('diff', '--no-renames', '--diff-filter=M', '--raw', '-z',
                      base, head, '--', *sorted(reviewed)).split('\0')
        edited = {path for header, path in zip(records[::2], records[1::2])
                  if header.startswith((':100644 100644 ', ':100755 100755 ')) and regular(path)}
        require(edited == reviewed, 'reviewed assets require in-place edits of regular files with unchanged mode')
        for path in sorted(reviewed):
            check_reviewed_text(base, path)
            check_reviewed_text(head, path)
    require(manifests, 'missing changed .github/backend-tests/<issue>.json for this diff')
    covered, groups = set(), {}
    changed_stats = {f: stats[f] for f in changed}
    for name, data in selections.items():
        covered.update(read_selection(name, data, changed_stats, groups))
    require(covered == changed and groups, 'manifest coverage does not match the actual diff')
    if policy_files:
        groups['policy'] = ['test_scope.py']
    mode = 'focused' if FIXTURES.intersection(groups) else 'assets'
    return mode, groups


def event_plan(event, data):
    if event == 'pull_request' and data['pull_request']['base']['ref'] == 'dev':
        pr = data['pull_request']
        return plan(event, pr['base']['sha'], pr['head']['sha'])
    if event == 'push' and data['ref'] == 'refs/heads/dev':
        return plan(event, data['before'], data['after'])
    return 'full', {}


if __name__ == '__main__':
    if sys.argv[1] == 'plan':
        mode, groups = plan(*sys.argv[2:])
    else:
        require(sys.argv[1] in ('ci', 'run'), 'unknown operation')
        mode, groups = event_plan(os.environ['GITHUB_EVENT_NAME'], json.loads(Path(os.environ['GITHUB_EVENT_PATH']).read_text()))
    summary = {k: {m: count or 1 for m, count in v.items()} if k in FIXTURES else v for k, v in groups.items()}
    print(f'Backend scope: {mode}', json.dumps(summary), flush=True)
    if sys.argv[1] == 'ci':
        with open(os.environ['GITHUB_OUTPUT'], 'a') as output:
            print(f'mode={mode}', file=output)
    elif sys.argv[1] == 'run':
        import focused
        require(mode in ('focused', 'assets'), 'expected focused checks')
        focused.run(groups)
