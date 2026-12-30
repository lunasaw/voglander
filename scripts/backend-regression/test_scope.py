"""No application, service or network access. Run from the repository root."""
import contextlib
import io
import json
import os
from pathlib import Path
import subprocess
import tempfile
import unittest
from unittest.mock import patch

import scope
import focused


ROOT = Path(__file__).resolve().parents[2]
SOURCE = 'voglander-service/src/main/java/io/github/lunasaw/voglander/Example.java'
TEST = 'voglander-web/src/test/java/io/github/lunasaw/voglander/ExampleTest.java'
CLASS = 'io.github.lunasaw.voglander.ExampleTest'
METHOD = CLASS + '#accepts'
OTHER = CLASS + '#rejects'
MANIFEST = '.github/backend-tests/42.json'
SUITE = 'scripts/backend-regression/test_issue_42.py'


def write(name, content):
    path = Path(name)
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(content)


def git(*args):
    return subprocess.check_output(['git', *args], text=True).strip()


class Isolated(unittest.TestCase):
    def setUp(self):
        work = tempfile.TemporaryDirectory()
        self.addCleanup(work.cleanup)
        self.addCleanup(os.chdir, os.getcwd())
        os.chdir(work.name)


class Selection(Isolated):
    def setUp(self):
        super().setUp()
        git('init', '-q', '-b', 'dev')
        git('config', 'user.name', 'Scope')
        git('config', 'user.email', 'scope@example.invalid')
        write(SOURCE, 'before\n')
        write(TEST, 'before\n')
        self.base = self.commit()
        self.request = dict(files=[SOURCE, TEST], reason='Check both paths', tests=[METHOD, OTHER])

    def commit(self):
        git('add', '.')
        git('-c', 'commit.gpgsign=false', 'commit', '-qm', 'fixture')
        return git('rev-parse', 'HEAD')

    def fix(self):
        write(SOURCE, 'after\n')
        write(TEST, 'after\n')
        write(MANIFEST, json.dumps(self.request))
        return self.commit()

    def test_pr_uses_merge_base_and_push_uses_before_after(self):
        git('branch', 'topic')
        write('pom.xml', 'another change\n')
        dev = self.commit()
        git('checkout', '-q', 'topic')
        head = self.fix()
        expected = ('focused', {'default': {METHOD: None, OTHER: None}})
        self.assertEqual(scope.plan('pull_request', dev, head), expected)
        self.assertEqual(scope.plan('push', self.base, head), expected)
        with self.assertRaises(ValueError):
            scope.plan('push', dev, head)  # undeclared POM removal

    def test_only_new_manifests_merged_and_deduplicated(self):
        self.fix()
        mapper = 'voglander-repository/src/main/resources/mapper/ExampleMapper.xml'
        write(mapper, 'changed\n')
        write('.github/backend-tests/43.json', json.dumps(dict(
            files=[mapper], reason='database', tests=[OTHER], fixture='postgres')))
        write('README.md', 'notes\n')
        head = self.commit()
        self.assertEqual(scope.plan('push', self.base, head),
                         ('focused', {'default': {METHOD: None, OTHER: None}, 'postgres': {OTHER: None}}))
        write(SOURCE, 'another change\n')
        with self.assertRaises(ValueError):  # stale manifest cannot authorize this change
            scope.plan('push', head, self.commit())

    def test_root_startup_guide_does_not_cover_other_paths(self):
        write('STARTUP.md', 'Mac quick start\n')
        head = self.commit()
        self.assertEqual(scope.plan('push', self.base, head), ('docs', {}))
        write('other/STARTUP.md', 'unreviewed\n')
        with self.assertRaisesRegex(ValueError, 'unmapped'):
            scope.plan('push', head, self.commit())

    def test_docs_policy_and_unmapped(self):
        for path, expected in [('docs/guide.md', 'docs'), ('deploy/single-site/VISION-RUNTIME.md', 'docs'),
                               ('scripts/backend-regression/scope.py', 'policy')]:
            before = git('rev-parse', 'HEAD')
            write(path, 'updated\n')
            self.assertEqual(scope.plan('push', before, self.commit()), (expected, {}))
        for path in ('.github/workflows/image-collection-db-e2e.yml',
                     '.github/workflows/tianyan-mysql-e2e.yml',
                     '.github/workflows/tianyan-paired-e2e.yml'):
            before = git('rev-parse', 'HEAD')
            write(path, 'updated\n')
            self.assertEqual(scope.plan('push', before, self.commit()), ('policy', {}))

    def test_shared_contract_policy_is_exact_and_never_swallows_business_changes(self):
        root = 'voglander-web/src/test/resources/apifox/shared/'
        for path in (root + 'contract.json', root + 'lock.json',
                     'scripts/backend-regression/shared_contract.py',
                     'scripts/backend-regression/test_shared_contract.py'):
            write(path, 'fixture\n')
        self.assertEqual(scope.plan('pull_request', self.base, self.commit()), ('policy', {}))
        write(SOURCE, 'business change\n')
        with self.assertRaises(ValueError):
            scope.plan('push', self.base, self.commit())
        write(SOURCE, 'before\n')
        write(root + 'unexpected.json', 'unreviewed\n')
        with self.assertRaisesRegex(ValueError, 'unmapped'):
            scope.plan('push', self.base, self.commit())

    def test_collaboration_entry_is_one_regular_markdown_file(self):
        self.check_skill_entry('contract-collaboration')

    def test_workflow_entry_is_one_regular_markdown_file(self):
        self.check_skill_entry('voglander-workflow')

    def check_skill_entry(self, name):
        path = f'.agents/skills/{name}/SKILL.md'
        write(path, 'first edition\n')
        added = self.commit()
        write(path, 'revised edition\n')
        changed = self.commit()
        for event in ('pull_request', 'push'):
            self.assertEqual(scope.plan(event, added, changed), ('policy', {}))
            self.assertEqual(scope.plan(event, self.base, changed), ('policy', {}))
        for other in (SOURCE, f'.agents/skills/{name}/run.sh',
                      '.agents/skills/other/SKILL.md'):
            with self.subTest(path=other):
                write(other, 'unrelated\n')
                with self.assertRaises(ValueError):
                    scope.plan('push', self.base, self.commit())
                git('restore', '--source', changed, '--', other)

    def test_collaboration_entry_rejects_non_documentation(self):
        self.check_skill_entry_rejects_non_documentation('contract-collaboration')

    def test_workflow_entry_rejects_non_documentation(self):
        self.check_skill_entry_rejects_non_documentation('voglander-workflow')

    def check_skill_entry_rejects_non_documentation(self, name):
        path = Path(f'.agents/skills/{name}/SKILL.md')
        write(str(path), 'original\n')
        base = self.commit()
        for content in (b'\0', b'bad\xff'):
            path.write_bytes(content)
            with self.assertRaises(ValueError):
                scope.plan('push', base, self.commit())
        write(str(path), 'executable\n')
        path.chmod(0o755)
        with self.assertRaises(ValueError):
            scope.plan('push', self.base, self.commit())
        path.unlink()
        with self.assertRaises(ValueError):
            scope.plan('push', base, self.commit())
        path.symlink_to(Path(SOURCE).absolute())
        with self.assertRaises(ValueError):
            scope.plan('push', self.base, self.commit())

    def test_project_skill_review_is_bounded(self):
        skill = '.agents/skills/voglander-development/SKILL.md'
        impact = '.agents/skills/voglander-development/references/impact.md'
        for path in (skill, impact):
            write(path, 'original\n')
        base = self.commit()
        for path in (skill, impact, 'docs/development/skill-validation.md'):
            write(path, 'reviewed\n')
        head = self.commit()
        self.assertEqual(scope.plan('pull_request', base, head), ('policy', {}))
        write('scripts/governance/gate.py', 'policy change\n')
        self.assertEqual(scope.plan('push', base, self.commit()), ('policy', {}))
        for path in (SOURCE, '.agents/skills/new/SKILL.md', '.agents/skills/voglander-development/run.sh'):
            with self.subTest(path=path):
                write(path, 'changed\n')
                with self.assertRaises(ValueError):
                    scope.plan('push', base, self.commit())
                if path == SOURCE:
                    write(path, 'before\n')
                else:
                    Path(path).unlink()

    def test_acceptance_references_are_limited_to_existing_reviewed_files(self):
        directory = '.agents/skills/voglander-development/references/'
        guides = [directory + name + '.md' for name in
                  ('e2e', 'gates', 'onvif', 'operations', 'runbook', 'sip')]
        other = directory + 'logs.md'
        write(other, 'original\n')
        before_guides = self.commit()
        for path in guides:
            write(path, 'original\n')
        base = self.commit()
        for path in guides:
            write(path, 'updated\n')
        head = self.commit()
        for event in ('pull_request', 'push'):
            self.assertEqual(scope.plan(event, base, head), ('policy', {}))
        with self.assertRaisesRegex(ValueError, 'existing regular Markdown'):
            scope.plan('push', before_guides, head)  # Newly added guides are not edits.
        for path in (other, SOURCE):
            with self.subTest(path=path):
                write(path, 'unrelated\n')
                with self.assertRaisesRegex(ValueError, 'unmapped'):
                    scope.plan('pull_request', base, self.commit())
                git('restore', '--source', base, '--', path)

    def test_skill_deletion_and_symlink_are_not_policy_docs(self):
        skill = Path('.agents/skills/voglander-debt/SKILL.md')
        write(skill, 'original\n')
        base = self.commit()
        skill.unlink()
        with self.assertRaises(ValueError):
            scope.plan('push', base, self.commit())
        skill.symlink_to(Path(SOURCE).absolute())
        with self.assertRaises(ValueError):
            scope.plan('push', base, self.commit())

    def test_governance_cannot_hide_unmapped_changes(self):
        write('scripts/governance/api/baseline.json', 'modified')
        self.assertEqual(scope.plan('push', self.base, self.commit()), ('policy', {}))
        write(SOURCE, 'business')
        with self.assertRaisesRegex(ValueError, 'missing changed'):
            scope.plan('push', self.base, self.commit())
        write('scripts/governance/unreviewed.py', 'unknown')
        with self.assertRaisesRegex(ValueError, 'unmapped'):
            scope.plan('push', self.base, self.commit())

    def test_small_unknown_requires_mapping_large_and_explicit_full_remain(self):
        for path in ('docs/tool.py', 'pom.xml', 'sql/new.sql'):
            write(path, 'change\n')
            with self.subTest(path=path), self.assertRaisesRegex(ValueError, 'unmapped'):
                scope.plan('push', self.base, self.commit())
        write(MANIFEST, json.dumps(dict(files=['docs/tool.py', 'pom.xml', 'sql/new.sql'],
                                        full=True, reason='reviewed full regression')))
        self.assertEqual(scope.plan('push', self.base, self.commit()), ('full', {}))
        git('reset', '--hard', self.base)
        write(SOURCE, 'line\n' * 1001)
        self.assertEqual(scope.plan('push', self.base, self.commit()), ('full', {}))

    def test_counts_are_bound_to_selected_methods(self):
        self.request.update(counts={OTHER: 2})
        self.assertEqual(scope.plan('push', self.base, self.fix())[1]['default'], {METHOD: None, OTHER: 2})
        for counts in ({OTHER: 0}, {OTHER: True}, {'missing': 2}):
            self.request['counts'] = counts
            with self.subTest(counts=counts), self.assertRaises(ValueError):
                scope.plan('push', self.base, self.fix())

    def test_no_empty_diff_or_wrong_checkout(self):
        head = self.fix()
        for before, after in [(head, head), (head, self.base), ('--help', head), ('dev', head)]:
            with self.subTest(before=before), self.assertRaises(ValueError):
                scope.plan('push', before, after)

    def test_unrelated_or_oversized_diff_does_not_shrink_checks(self):
        for path, body in [('pom.xml', 'change'), ('unknown', 'new'), (SOURCE, 'line\n' * 1100)]:
            git('reset', '--hard', self.base)
            self.fix()
            write(path, body)
            with self.subTest(path=path), self.assertRaises(ValueError):
                scope.plan('push', self.base, self.commit())

    def test_manifest_must_be_exact_data(self):
        head = self.fix()
        for change in [dict(files=[]), dict(files=[SOURCE]), dict(files=[SOURCE, TEST, 'extra']),
                       dict(reason=' '), dict(tests=[]), dict(tests=[CLASS]), dict(tests=[METHOD + '*']),
                       dict(tests=[METHOD + '\n-DskipTests']), dict(tests=[METHOD + ',X']),
                       dict(tests=['$(false)']), dict(tests=[METHOD.replace('Example', 'Other')]),
                       dict(fixture='--help'), dict(command='true')]:
            write(MANIFEST, json.dumps(self.request | change))
            with self.subTest(change=change), self.assertRaises(ValueError):
                scope.plan('pull_request', self.base, self.commit())
        write(MANIFEST, '{"tests":[],' + json.dumps(self.request)[1:])
        with self.assertRaises(ValueError):
            scope.plan('push', self.base, self.commit())
        Path(MANIFEST).unlink()
        with self.assertRaises(ValueError):
            scope.plan('push', head, self.commit())

    def test_changed_test_requires_its_own_target(self):
        write(TEST.replace('ExampleTest', 'OtherTest'), 'other test\n')
        self.request['tests'] = [METHOD.replace('Example', 'Other')]
        base = self.commit()
        with self.assertRaises(ValueError):
            scope.plan('push', base, self.fix())

    def test_mixed_policy_and_java_run_both_checks(self):
        write('.github/workflows/maven-build.yml', 'updated\n')
        mode, groups = scope.plan('push', self.base, self.fix())
        self.assertEqual(mode, 'focused')
        self.assertEqual(groups, {'default': {METHOD: None, OTHER: None}, 'policy': ['test_scope.py']})

    def test_asset_only_or_mixed_requires_a_fixed_issue_suite(self):
        asset = 'scripts/backend-regression/test_issue_42.py'
        write(asset, 'offline test\n')
        write(MANIFEST, json.dumps(dict(files=[asset], reason='selection', assets=['Case.test_gate'])))
        self.assertEqual(scope.plan('push', self.base, self.commit()), ('assets', {'assets:42': ['Case.test_gate']}))
        self.request.update(files=[SOURCE, TEST, asset], assets=['Case.test_gate'], fixture=['redis', 'default'])
        self.assertEqual(scope.plan('push', self.base, self.fix()),
                         ('focused', {'assets:42': ['Case.test_gate'], 'redis': {METHOD: None, OTHER: None}, 'default': {METHOD: None, OTHER: None}}))
        del self.request['tests']
        del self.request['fixture']
        with self.assertRaises(ValueError):
            scope.plan('push', self.base, self.fix())

    def test_only_regression_runtime_dockerfile_is_an_acceptance_asset(self):
        test = 'scripts/backend-regression/test_issue_42.py'
        image = 'scripts/backend-regression/Dockerfile'
        write(test, 'offline test\n')
        write(image, 'FROM scratch\n')
        with self.assertRaises(ValueError):
            scope.plan('push', self.base, self.commit())  # must stay issue-scoped
        selection = dict(files=[test, image], reason='runtime image', assets=['Case.test_readable'])
        write(MANIFEST, json.dumps(selection))
        head = self.commit()
        for event in ('pull_request', 'push'):
            self.assertEqual(scope.plan(event, self.base, head), ('assets', {'assets:42': ['Case.test_readable']}))
        for other in ('Dockerfile', 'scripts/backend-regression/other/Dockerfile'):
            write(other, 'FROM scratch\n')
            selection['files'].append(other)
            write(MANIFEST, json.dumps(selection))
            with self.subTest(other=other), self.assertRaises(ValueError):
                scope.plan('push', self.base, self.commit())
            Path(other).unlink()
            selection['files'].pop()

    def edit_assets(self, *paths):
        for path in paths:
            write(path, 'before\n')
        write(SUITE, 'old check\n')
        self.base = self.commit()
        for path in paths:
            write(path, 'after\n')
        write(SUITE, 'new check\n')
        self.request = dict(files=[*paths, SUITE], reason='check assets', assets=['Case.test_config'])
        write(MANIFEST, json.dumps(self.request))

    def test_only_matching_sip_release_properties_can_change_in_root_pom(self):
        pom = ('<project><properties><gb28181-proxy.version>1.8.14</gb28181-proxy.version>'
               '<sip-gateway.version>1.8.14</sip-gateway.version></properties></project>')
        tools = ['scripts/build-gb-local.sh', 'scripts/gb-local.py', 'scripts/test_gb_local.py']
        self.edit_assets('pom.xml', *tools)
        write('pom.xml', pom)
        self.base = self.commit()
        write(SUITE, 'new sip checks\n')
        for path in tools:
            write(path, 'use published sdk\n')
        bumped = pom.replace('1.8.14', '1.8.15')
        write('pom.xml', bumped)
        write(MANIFEST, json.dumps(self.request | dict(reason='verify SDK upgrade')))
        head = self.commit()
        for event in ('pull_request', 'push'):
            self.assertEqual(scope.plan(event, self.base, head), ('assets', {'assets:42': ['Case.test_config']}))
        for bad in (bumped + ' ', bumped.replace('1.8.15', '1.8.16', 1),
                    bumped.replace('1.8.15', '1.8.15-SNAPSHOT'), bumped.replace('project', 'other')):
            write('pom.xml', bad)
            with self.subTest(bad=bad), self.assertRaisesRegex(ValueError, 'unmapped'):
                scope.plan('push', self.base, self.commit())

    def test_only_the_existing_single_site_build_can_select_offline_checks(self):
        self.edit_assets('deploy/single-site/Dockerfile')
        head = self.commit()
        for event in ('pull_request', 'push'):
            self.assertEqual(scope.plan(event, self.base, head), ('assets', {'assets:42': ['Case.test_config']}))
        other = 'deploy/single-site/Dockerfile.artifacts'
        write(other, 'FROM scratch\n')
        self.request['files'].append(other)
        write(MANIFEST, json.dumps(self.request))
        with self.assertRaisesRegex(ValueError, 'unmapped'):
            scope.plan('push', self.base, self.commit())

    def test_coverage_launcher_requires_review_and_cannot_hide_java(self):
        launcher = 'generate-coverage-report.sh'
        self.edit_assets(launcher)
        head = self.commit()
        for event in ('pull_request', 'push'):
            self.assertEqual(scope.plan(event, self.base, head), ('assets', {'assets:42': ['Case.test_config']}))
        write(SOURCE, 'changed\n')
        with self.assertRaisesRegex(ValueError, 'manifest coverage'):
            scope.plan('push', self.base, self.commit())
        self.request['files'] += [SOURCE, TEST]
        self.request['tests'] = [METHOD, OTHER]
        self.assertEqual(scope.plan('push', self.base, self.fix())[0], 'focused')
        write('other-coverage.sh', 'other\n')
        with self.assertRaisesRegex(ValueError, 'unmapped'):
            scope.plan('push', self.base, self.commit())

    def test_zlm_and_menu_edits_select_assets_and_count_with_java(self):
        self.edit_assets(
            'deploy/single-site/zlm.ini', 'deploy/single-site/zlm-entrypoint.sh',
            'deploy/acceptance-onebox/zlm.ini', 'deploy/acceptance-onebox/zlm-entrypoint.sh',
            'sql/migration/mysql/1.0.9-durable-business-task-engine.sql',
            'sql/migration/mysql/1.0.10-menu-restructure.sql',
            'sql/migration/postgresql/1.0.9-durable-business-task-engine.sql',
            'sql/migration/postgresql/1.0.10-menu-restructure.sql',
            'sql/migration/sqlite/1.0.9-durable-business-task-engine.sql',
            'sql/migration/sqlite/1.0.10-menu-restructure.sql')
        head = self.commit()
        assets = {'assets:42': ['Case.test_config']}
        for event in ('pull_request', 'push'):
            self.assertEqual(scope.plan(event, self.base, head), ('assets', assets))
        self.request['files'].extend([SOURCE, TEST])
        with self.assertRaisesRegex(ValueError, 'production changes require JUnit'):
            scope.plan('push', self.base, self.fix())
        self.request['tests'] = [METHOD]
        head = self.fix()
        for event in ('pull_request', 'push'):
            self.assertEqual(scope.plan(event, self.base, head),
                             ('focused', assets | {'default': {METHOD: None}}))
        extra = SOURCE.replace('Example', 'Other')
        write(extra, 'extra\n')
        self.request['files'].append(extra)
        with self.assertRaisesRegex(ValueError, 'broad change'):
            scope.plan('push', self.base, self.fix())

    def test_zlm_and_menu_edits_exclude_adjacent_paths(self):
        others = ('deploy/single-site/zlm.conf', 'deploy/other/zlm.ini', 'zlm-entrypoint.sh',
                  'sql/migration/mysql/1.0.9-durable-business-task-engine-validation.sql',
                  'sql/migration/sqlite/1.0.11-menu-restructure.sql',
                  'sql/migration/other/1.0.10-menu-restructure.sql')
        for path in others:
            write(path, 'before\n')
        self.edit_assets('deploy/acceptance-onebox/zlm.ini')
        for path in others:
            write(path, 'after\n')
            write(MANIFEST, json.dumps(self.request | dict(files=[*self.request['files'], path])))
            with self.subTest(path=path), self.assertRaisesRegex(ValueError, 'unmapped'):
                scope.plan('pull_request', self.base, self.commit())
            write(path, 'before\n')

    def test_zlm_and_menu_edits_must_be_in_place(self):
        git('config', 'core.filemode', 'true')
        original = self.base
        path = Path('deploy/single-site/zlm-entrypoint.sh')
        self.edit_assets(str(path))
        with self.assertRaisesRegex(ValueError, 'in-place'):
            scope.plan('push', original, self.commit())  # newly added path
        path.chmod(0o755)
        for content in (b'after\n', b'before\n'):
            path.write_bytes(content)
            with self.subTest(content=content), self.assertRaisesRegex(ValueError, 'in-place'):
                scope.plan('push', self.base, self.commit())
        path.chmod(0o644)
        path.write_bytes(b'\x00binary')
        with self.assertRaisesRegex(ValueError, 'unmapped'):
            scope.plan('push', self.base, self.commit())
        path.unlink()
        with self.assertRaisesRegex(ValueError, 'in-place'):
            scope.plan('push', self.base, self.commit())
        path.symlink_to(Path(SOURCE).absolute())
        with self.assertRaisesRegex(ValueError, 'in-place'):
            scope.plan('push', self.base, self.commit())

    def test_zlm_and_menu_edits_check_both_complete_git_blobs(self):
        path = 'sql/migration/mysql/1.0.9-durable-business-task-engine.sql'
        # Keep the regression past Git's binary detection window even if the migration shrinks.
        original = (ROOT / path).read_bytes().ljust(9591, b' ')
        write('deploy/single-site/zlm.ini', 'unchanged\x00')
        write(path, '')
        selection = dict(files=[path, SUITE], reason='long text', assets=['Case.test_config'])
        expected = ('assets', {'assets:42': ['Case.test_config']})
        for label, modified, valid in (
                ('Chinese', original + '-- 菜单\n'.encode(), True),
                ('NUL inside', original[:9000] + b'\x00' + original[9000:], False),
                ('NUL at end', original + b'\x00', False),
                ('invalid UTF-8', original + b'\xff\xfe', False),
                ('truncated UTF-8', original + b'\xe4\xb8', False)):
            for reverse in (False, True):
                before, after = (modified, original) if reverse else (original, modified)
                Path(path).write_bytes(before)
                Path(MANIFEST).unlink(missing_ok=True)
                write(SUITE, 'old check\n')
                base = self.commit()
                Path(path).write_bytes(after)
                write(MANIFEST, json.dumps(selection))
                write(SUITE, 'new check\n')
                head = self.commit()
                for event in ('pull_request', 'push'):
                    with self.subTest(label=label, reverse=reverse, event=event):
                        if valid:
                            self.assertEqual(scope.plan(event, base, head), expected)
                        else:
                            with self.assertRaises(ValueError):
                                scope.plan(event, base, head)

    def test_zlm_and_menu_edits_require_changed_suite_and_exact_manifest(self):
        git('config', 'core.filemode', 'true')
        path = 'sql/migration/mysql/1.0.10-menu-restructure.sql'
        self.edit_assets(path)
        Path(MANIFEST).unlink()
        with self.assertRaisesRegex(ValueError, 'missing changed'):
            scope.plan('push', self.base, self.commit())
        write(SUITE, 'old check\n')
        write(MANIFEST, json.dumps(self.request))
        with self.assertRaisesRegex(ValueError, 'outside'):
            scope.plan('push', self.base, self.commit())
        Path(SUITE).chmod(0o755)
        with self.assertRaisesRegex(ValueError, 'script content'):
            scope.plan('push', self.base, self.commit())
        Path(SUITE).chmod(0o644)
        write(SUITE, 'new check\n')
        other = MANIFEST.replace('42', '43')
        Path(MANIFEST).rename(other)
        with self.assertRaisesRegex(ValueError, 'test_issue'):
            scope.plan('push', self.base, self.commit())
        Path(other).unlink()
        for change in (dict(files=[SUITE]), dict(files=[path]), dict(assets=[]),
                       dict(assets=['Case.test_config;true'])):
            write(MANIFEST, json.dumps(self.request | change))
            with self.subTest(change=change), self.assertRaises(ValueError):
                scope.plan('push', self.base, self.commit())

    def test_zlm_and_menu_edits_count_toward_line_limit(self):
        path = 'sql/migration/sqlite/1.0.9-durable-business-task-engine.sql'
        self.edit_assets(path)
        write(path, 'after\n' * 999)  # plus one removed line
        self.assertEqual(scope.plan('push', self.base, self.commit()), ('assets', {'assets:42': ['Case.test_config']}))
        write(path, 'after\n' * 1000)
        with self.assertRaisesRegex(ValueError, 'broad change'):
            scope.plan('push', self.base, self.commit())

    def test_asset_target_cannot_supply_file_or_command(self):
        asset = 'scripts/backend-regression/test_issue_42.py'
        write(asset, 'offline test\n')
        for targets in [[], ['Case.test_ok;true'], ['module.Case.test_ok'], ['../other.py']]:
            write(MANIFEST, json.dumps(dict(files=[asset], reason='invalid', assets=targets)))
            with self.subTest(targets=targets), self.assertRaises(ValueError):
                scope.plan('push', self.base, self.commit())

    def test_dispatch_and_other_branches_keep_full_mode(self):
        for event, data in [('workflow_dispatch', {}), ('pull_request', {'pull_request': {'base': {'ref': 'master'}}}),
                            ('push', {'ref': 'refs/heads/master'})]:
            self.assertEqual(scope.event_plan(event, data), ('full', {}))


class Results(Isolated):
    def report(self, names, status='', **changes):
        counts = dict(tests=len(names), failures=0, errors=0, skipped=0) | changes
        attrs = ' '.join(f'{key}="{value}"' for key, value in counts.items())
        cases = ''.join(f'<testcase classname="{CLASS}" name="{name}">{status}</testcase>' for name in names)
        write(focused.REPORTS / f'TEST-{CLASS}.xml', f'<testsuite {attrs}>{cases}</testsuite>')

    def test_missing_stale_or_incomplete_results_fail(self):
        with self.assertRaises(ValueError):
            focused.verify([METHOD])
        self.report(['accepts'])
        with self.assertRaises(ValueError):
            focused.verify([METHOD, OTHER])
        with patch('focused.subprocess.run') as run, self.assertRaises(ValueError):
            focused.run({'default': [METHOD]})
        run.assert_not_called()

    def test_even_one_skipped_failed_or_extra_case_blocks(self):
        for mark in ['skipped', 'failure', 'error']:
            self.report(['accepts'], f'<{mark}/>')
            with self.subTest(mark=mark), self.assertRaises(ValueError):
                focused.verify([METHOD])
        for counts in [dict(skipped=1), dict(errors=1), dict(failures=1), dict(tests=0)]:
            self.report(['accepts'], **counts)
            with self.subTest(counts=counts), self.assertRaises(ValueError):
                focused.verify([METHOD])
        self.report(['accepts', 'unexpected'])
        with self.assertRaises(ValueError):
            focused.verify([METHOD])

    def test_parameterized_cases_cannot_be_missing_duplicated_or_undeclared(self):
        expected = {METHOD: None, OTHER: 2}
        self.report(['accepts', 'rejects(String)[1]', 'rejects(String)[2]'])
        focused.verify(expected)
        with self.assertRaises(ValueError):
            focused.verify([METHOD, OTHER])
        for indices in [[1], [1, 1], [1, 3], [1, 2, 3]]:
            self.report(['accepts'] + [f'rejects(String)[{i}]' for i in indices])
            with self.subTest(indices=indices), self.assertRaises(ValueError):
                focused.verify(expected)

    def test_temp_dir_parameters_count_as_one_ordinary_invocation(self):
        names = ['validateFile_outsideRoot', 'validateFile_ok', 'startPush_thenStop',
                 'startPushViaZlm_closesStaleReservedStream', 'stopByCallId_match']
        self.report(['accepts'] + [f'{name}(Path)' for name in names])
        methods = [METHOD] + [f'{CLASS}#{name}' for name in names]
        focused.verify(methods)
        focused.verify(dict.fromkeys(methods, 1))

    def test_indexed_path_still_requires_declared_invocations(self):
        self.report(['accepts(Path)[1]', 'accepts(Path)[2]'])
        focused.verify({METHOD: 2})
        with self.assertRaises(ValueError):
            focused.verify([METHOD])

    def test_temp_dir_signature_does_not_hide_malformed_or_incomplete_reports(self):
        for names in [
            ['accepts(Path)', 'accepts'], ['accepts(Path)', 'accepts(Path)'], ['rejects(Path)'],
            ['accepts(String)'], ['accepts()'], ['accepts(Path)(Path)'], ['accepts(Path) extra'],
            ['accepts(Path)[1](Path)[1]'],
        ]:
            self.report(names)
            with self.subTest(names=names), self.assertRaises(ValueError):
                focused.verify({METHOD: 1})
        for names in [['accepts(Path)'], ['accepts(Path)', 'accepts(Path)[1]']]:
            self.report(names)
            with self.subTest(names=names), self.assertRaises(ValueError):
                focused.verify({METHOD: 2})

    def check_maven_failure(self, log, expected, code=1, metrics=''):
        def fail(argv, **kwargs):
            self.assertEqual(kwargs['stderr'], subprocess.STDOUT)
            kwargs['stdout'].write(log)
            raise subprocess.CalledProcessError(code, argv)

        output = io.StringIO()
        flags = ['-Dprivate=/private/config']
        with patch('focused.fixture', return_value=contextlib.nullcontext((flags, {'SECRET': 'private'}))), \
                patch('focused.subprocess.run', side_effect=fail) as command, \
                contextlib.redirect_stdout(output), contextlib.redirect_stderr(output), \
                self.assertRaises(SystemExit) as stopped:
            focused.run({'default': [METHOD], 'redis': [OTHER]})
        self.assertEqual(stopped.exception.code, code)
        command.assert_called_once()
        self.assertEqual(output.getvalue(), 'Running default: 1 methods\n' + metrics
                         + f'Maven failure: {expected} exit={code}\n')

    def test_maven_resolution_before_testing(self):
        for header, detail, expected in [
            (b'Failed to execute goal on project private: Could not resolve dependencies for project private',
             b'Could not transfer artifact private from/to private: status code: 429, private',
             'stage=dependencies reason=rate-limit'),
            (b'Unresolveable build extension: Plugin private or one of its dependencies could not be resolved:',
             b'Non-resolvable import POM: Could not find artifact private', 'stage=model reason=not-found'),
            (b'Plugin private or one of its dependencies could not be resolved:',
             b'Could not transfer artifact private: Read timed out', 'stage=plugins reason=timeout'),
            (b'[FATAL] Non-resolvable parent POM for private: Could not find artifact private',
             b'private', 'stage=model reason=not-found'),
            (b'Non-resolvable parent POM for private: Cannot access private in offline mode',
             b'private', 'stage=model reason=offline'),
            (b'Failed to read artifact descriptor for private', b'Could not transfer artifact private: PKIX path',
             'stage=artifact-resolution reason=tls'),
            (b'Could not transfer artifact private', b'status code: 403',
             'stage=artifact-resolution reason=access-denied'),
            (b'Could not resolve dependencies for project private',
             b'Could not transfer artifact private', 'stage=dependencies reason=transfer'),
        ]:
            with self.subTest(expected=expected):
                self.check_maven_failure(b'\x1b[31m[ERROR]\x1b[0m ' + header + b'\n[ERROR] ' + detail
                                         + b' https://private:private@invalid/private?key=private\n', expected)

    def test_maven_failed_goal_and_test_fork_are_distinct(self):
        for goal, detail, expected in [
            (b'compiler-plugin:3.13.0:compile', b'Compilation failure', 'stage=compile reason=compilation'),
            (b'compiler-plugin:3.13.0:testCompile', b'Compilation failure', 'stage=test-compile reason=compilation'),
            (b'surefire-plugin:3.5.2:test', b'No tests matching pattern private were executed!',
             'stage=surefire reason=no-tests'),
            (b'surefire-plugin:3.5.2:test', b'The forked VM terminated without properly saying goodbye',
             'stage=surefire reason=fork'),
        ]:
            with self.subTest(expected=expected):
                self.check_maven_failure(b'[ERROR] Failed to execute goal org.apache.maven.plugins:maven-'
                                         + goal + b' (private) on project private:\n[ERROR] ' + detail
                                         + b' /private/config\n', expected, code=2)

    def test_maven_unknown_or_empty_failure_does_not_echo_input(self):
        for log in (b'', b'\xff[INFO] fake Compilation failure\n[ERROR] private /private/request\n'
                    b'Authorization: Bearer private\n::error::private\n'):
            with self.subTest(empty=not log):
                self.check_maven_failure(log, 'stage=unknown reason=unknown')

    def test_maven_plain_compiler_and_launcher_errors(self):
        self.check_maven_failure(b'COMPILATION ERROR : \n/private/file.java', 'stage=compile reason=compilation')
        self.check_maven_failure(b'The JAVA_HOME environment variable is not defined correctly,\n/private/java',
                                 'stage=launch reason=runtime')

    def test_maven_missing_executable_hides_path(self):
        output = io.StringIO()
        with patch('focused.subprocess.run', side_effect=FileNotFoundError('/private/mvn')), \
                contextlib.redirect_stdout(output), contextlib.redirect_stderr(output), \
                self.assertRaises(SystemExit) as stopped:
            focused.run({'default': [METHOD]})
        self.assertEqual(stopped.exception.code, 1)
        self.assertEqual(output.getvalue(), 'Running default: 1 methods\nMaven failure: stage=launch reason=not-found\n')

    def test_failed_maven_prints_metrics_without_raw_logs(self):
        metrics = 'Tests run: 2, Failures: 1, Errors: 0, Skipped: 0'
        self.check_maven_failure(b'[ERROR] Expected status code: 403\nprivate ' + metrics.encode() + b' private',
                                 'stage=surefire reason=test-failure', metrics=metrics + '\n')

    def test_exact_maven_argv_and_fresh_per_fixture_reports(self):
        commands = []

        def maven(argv, **kwargs):
            self.assertFalse(kwargs.get('shell', False))
            commands.append(argv)
            self.report(['accepts', 'rejects'] if len(commands) == 1 else ['rejects'])

        with patch('focused.subprocess.run', side_effect=maven), \
                patch('focused.fixture', side_effect=lambda kind: contextlib.nullcontext(([], {}))):
            focused.run({'default': {METHOD: None, OTHER: None}, 'redis': [OTHER]})
        self.assertEqual(len(commands), 2)
        for args, targets in zip(commands, [METHOD + ',' + OTHER, OTHER]):
            self.assertEqual(args[0], 'mvn')
            self.assertIn('-Pembedded-zlm', args)
            self.assertIn('-Dweb.build.directory=target', args)
            self.assertIn('-Dtest=' + targets, args)
            self.assertIn('test', args)

    def test_offline_asset_method_is_checked_not_discovered_broadly(self):
        write('scripts/backend-regression/test_issue_42.py',
              'import unittest\nclass Case(unittest.TestCase):\n'
              '    def test_ok(self): pass\n'
              '    @unittest.skip("skip")\n    def test_skip(self): pass\n'
              '    def test_other(self): self.fail()\n')
        with contextlib.redirect_stderr(io.StringIO()):
            focused.run({'assets:42': ['Case.test_ok']})
        for method in ('test_missing', 'test_skip', 'test_other'):
            with self.subTest(method=method), contextlib.redirect_stderr(io.StringIO()), self.assertRaises(ValueError):
                focused.run({'assets:42': ['Case.' + method]})

    def test_postgres_uses_ephemeral_env_and_cleans_up_on_error(self):
        write('sql/voglander-postgresql.sql', 'first')
        write('sql/migrations/1.0.13-regional-media.sql', 'second')
        passwords = set()
        with patch('focused.subprocess.check_output', return_value='fixture') as create, \
                patch('focused.subprocess.run') as command:
            command.return_value.returncode = 0
            for name in ['postgres', 'postgres-regional']:
                with self.assertRaisesRegex(RuntimeError, 'simulated failure'):
                    with focused.fixture(name) as (flags, env):
                        secret = create.call_args.kwargs['env']['POSTGRES_PASSWORD']
                        passwords.add(secret)
                        self.assertEqual(secret, env['SPRING_DATASOURCE_DYNAMIC_DATASOURCE_MASTER_PASSWORD'])
                        self.assertNotIn(secret, str(create.call_args.args) + str(flags))
                        raise RuntimeError('simulated failure')
                command.assert_called_with(['docker', 'rm', '-fv', 'fixture'], check=True)
            self.assertEqual(len(passwords), 2)
            self.assertEqual([c.kwargs['input'] for c in command.call_args_list if 'input' in c.kwargs],
                             [b'first', b'first', b'second'])

    def test_zero_exit_without_report_is_not_success(self):
        with patch('focused.subprocess.run'), self.assertRaises(ValueError):
            focused.run({'default': [METHOD]})


class Workflows(unittest.TestCase):
    def test_package_job_test_selectors_exist(self):
        workflow = (ROOT / '.github/workflows/maven-build.yml').read_text()
        root = ROOT / 'voglander-web/src/test/java'
        classes = {'.'.join(p.relative_to(root).with_suffix('').parts) for p in root.rglob('*.java')}
        for line in workflow.splitlines():
            if '-Dtest=' in line:
                for name in line.split('-Dtest=', 1)[1].split()[0].split(','):
                    self.assertTrue(any(c == name or c.endswith('.' + name) for c in classes), name)

    def test_original_jobs_and_full_steps_are_retained_and_guarded(self):
        for name, workflow, job, markers in [
            ('backend-regression', 'Backend regression', 'full',
             ['generate-coverage-report.sh', 'replay.sh', 'plugin-menu.test.mjs']),
            ('maven-build', 'GitHub CI', 'build',
             ['-Dtest=OnvifSdkAdapterTest', '-Dtest=VisionPluginRegistryHttpTest'])]:
            body = (ROOT / f'.github/workflows/{name}.yml').read_text()
            self.assertIn('name: ' + workflow + '\n', body)
            self.assertIn(f'\n  {job}:\n', body)
            self.assertIn('scope.py ci', body)
            self.assertIn('fetch-depth: 0', body)
            self.assertIn('pull_request:', body)
            self.assertIn('push:', body)
            steps = body.split('\n      - ')
            for marker in markers:
                step, = [s for s in steps if marker in s]
                self.assertIn("if: steps.scope.outputs.mode == 'full'\n", step)
            if job == 'full':
                self.assertIn('workflow_dispatch:', body)
                self.assertIn('scope.py run', body)
                self.assertIn('test_scope.py', body)
            else:
                self.assertIn('- master', body)
                self.assertNotIn('scope.py run', body)
                self.assertIn('clean package -DskipTests=true', body)


if __name__ == '__main__':
    unittest.main()
