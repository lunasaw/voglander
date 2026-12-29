import os
import subprocess
import hashlib
import json
import tempfile
import unittest
from pathlib import Path

import gate


class GateTests(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.root = Path(tmp.name)

    def test_precision(self):
        entry = dict(fingerprint='a', count=2, member='save')
        self.assertFalse(gate.compare([entry], [entry]))
        for other in (dict(entry, count=3), dict(entry, member='read'), dict(entry, fingerprint='b')):
            with self.assertRaises(ValueError):
                gate.compare([entry], [other])
        self.assertTrue(gate.compare([entry], []))
        with self.assertRaises(ValueError):
            gate.compare([], [entry])
        for bad in ([entry, entry], [dict(entry, count=True)]):
            with self.assertRaises(ValueError):
                gate.compare([entry], bad)

    def test_arc(self):
        gate.poms(Path('.'))
        for pom in [Path('pom.xml'), *Path('.').glob('voglander-*/pom.xml')]:
            dest = self.root / pom
            dest.parent.mkdir(exist_ok=True)
            dest.write_bytes(pom.read_bytes())
        common = self.root / 'voglander-common/pom.xml'
        text = common.read_text()
        edge = '<dependency><groupId>io.github.lunasaw</groupId><artifactId>voglander-web</artifactId><scope>test</scope></dependency>'
        common.write_text(text.replace('<dependencies>', '<dependencies>' + edge, 1))
        gate.poms(self.root)
        common.write_text(common.read_text().replace('<scope>test</scope>', ''))
        with self.assertRaisesRegex(ValueError, 'ARC-01'):
            gate.poms(self.root)
        common.write_text(text)
        (self.root / 'parallel').mkdir()
        (self.root / 'parallel/pom.xml').write_text(text)
        with self.assertRaisesRegex(ValueError, 'ARC-01'):
            gate.poms(self.root)

    def test_evidence(self):
        record = self.root / 'record'
        sha = 'a' * 40
        data = dict(sha=sha, qaSha=sha, qa='reviewer', developer='developer', checkRecord='check',
                    qaRecord='review', scope='media', executor='test', result='passed', apiAffected=True)
        for file in ('a','b'):
            (self.root / file).write_bytes(b'opaque evidence bytes')
        item = dict(endpoint=1, project=1, case=1, branch=1, version=1, scenario='case',
                    frontend='a', backend='b', sha256=hashlib.sha256((self.root/'a').read_bytes()).hexdigest())
        data['scenarios'] = [item]
        record.write_text(json.dumps(data))
        gate.evidence(record, sha)
        for change in (dict(qa='DEVELOPER '), dict(qaSha='b'*40), dict(scenarios=[]),
                       dict(qaRecord=''), dict(scenarios=[dict(item, frontend='b')]),
                       dict(scenarios=[dict(item, sha256='0'*64)])):
            record.write_text(json.dumps(data | change))
            with self.assertRaisesRegex(ValueError, 'FLOW-01'):
                gate.evidence(record, sha)

    def test_sdk_and_route_checkers_require_independent_review(self):
        base = gate.git('rev-parse', 'HEAD')
        scripts = ('prepare_sip.py', 'inventory.py', 'summary.py', 'test_gates.py')
        for checker in ['generate-coverage-report.sh', *('scripts/backend-regression/' + s for s in scripts)]:
            with self.subTest(checker=checker):
                gate.guard(base, {checker})
                for production in ('pom.xml', 'voglander-web/src/main/java/Example.java', 'sql/upgrade.sql'):
                    with self.assertRaisesRegex(ValueError, 'FLOW-01'):
                        gate.guard(base, {checker, production})

    def test_reports(self):
        report = self.root / 'TEST-Example.xml'
        record = self.root / 'selection'
        sha = 'b' * 40
        report.write_text('<testsuite tests="1" failures="0" errors="0" skipped="0">'
                          '<testcase classname="Example" name="works"/></testsuite>')
        issued = report.stat().st_mtime_ns
        data = dict(sha=sha, startedNs=issued, reports=str(self.root), tests={'Example#works':1})
        record.write_text(json.dumps(data))
        gate.verify_reports(record, sha, True)
        for change in (dict(startedNs=issued+1), dict(sha='c'*40), dict(tests={}),
                       dict(tests={'Example#other': 1}), dict(tests={'Example#works':2})):
            record.write_text(json.dumps(data | change))
            with self.assertRaises(ValueError):
                gate.verify_reports(record, sha, True)
        record.write_text(json.dumps(data))
        report.write_text(report.read_text().replace('/>', '><skipped/></testcase>'))
        with self.assertRaises(ValueError):
            gate.verify_reports(record, sha, True)

    def test_links(self):
        doc = self.root / 'sample.md'
        doc.write_text('[valid](sample.md#check)\n## Check\n')
        gate.links([doc])
        for target in ('missing.md', 'sample.md#wrong', 'sample.md#L200'):
            doc.write_text(f'[invalid]({target})')
            with self.assertRaisesRegex(ValueError, 'CODE-01'):
                gate.links([doc])

    def test_docs_check_project_skill_references(self):
        here = Path.cwd()
        self.addCleanup(os.chdir, here)
        os.chdir(self.root)
        for path in ['AGENTS.md', 'CLAUDE.md'] + [
                f'docs/development/{name}.md' for name in (
                    'gates', 'api-rules', 'data-rules', 'references', 'workflow',
                    'audit-map', 'governance-review')]:
            Path(path).parent.mkdir(parents=True, exist_ok=True)
            Path(path).write_text('[same](AGENTS.md)' if path == 'AGENTS.md' else '')
        skill = Path('.agents/skills/voglander-debt/SKILL.md')
        skill.parent.mkdir(parents=True)
        skill.write_text('[current](../../../AGENTS.md)')
        gate.docs()
        skill.write_text('[missing](missing.md)')
        with self.assertRaisesRegex(ValueError, 'CODE-01'):
            gate.docs()
        skill.unlink()
        skill.symlink_to('../../../AGENTS.md')
        with self.assertRaisesRegex(ValueError, 'invalid skill path'):
            gate.docs()

    def test_sources(self):
        with self.assertRaises(ValueError):
            gate.source_scan(self.root)
        file = self.root / 'voglander-web/src/main/java/io/github/lunasaw/voglander/Sample.java'
        file.parent.mkdir(parents=True)
        def scan(body):
            file.write_text('package io.github.lunasaw.voglander; class Sample {' + body + '}')
            return gate.source_scan(self.root)
        self.assertFalse(scan('void ok() { registry.lookup(id); service.removeById(id); }'))
        body = 'recordDetailedProcessingResult(input, phase, status);' * 8
        self.assertEqual(len(scan('void a(){' + body + '} void b(){' + body + '}')), 2)
        bad = 'void f() { service.remove(null); }'
        first = scan(bad)
        self.assertEqual(first[0]['rule'], 'TX-01')
        self.assertEqual(first, scan(bad.replace('remove(', 'remove( /*why*/\n')))
        self.assertEqual(scan(bad.replace('service.remove(null);', 'service.remove(null);'*2))[0]['count'], 2)
        self.assertNotEqual(first, scan(bad.replace('f()', 'g()')))
        self.assertEqual({x['rule'] for x in scan("""
          @ExceptionHandler Object h(Exception e) {
            if (dto.getDeviceId().startsWith("onvif-")) return AjaxResult.error(e.getMessage());
            if (handler instanceof Gb28181MediaProtocolHandler) return null;
            Executors.newCachedThreadPool(); return null;
          }
          @ConditionalOnProperty(name="voglander.protocol-lab.enabled",havingValue="true",matchIfMissing=true)
          class LabMediaPushService {}
        """)}, {'ERR-01','SPI-01','ASYNC-01','CFG-01'})
        file.unlink()
        file = self.root / 'voglander-web/src/test/java/io/github/lunasaw/voglander/SampleTest.java'
        file.parent.mkdir(parents=True)
        self.assertFalse(scan('@Test void ok(){ assertTrue(worker.isTerminated()); }'))
        self.assertEqual(scan('@Test void bad(){assertTrue(true); }')[0]['rule'], 'TEST-01')
        self.assertEqual(len(scan('@Test void bad(){assertTrue((true));assertEquals(1,1);}')), 2)
        self.assertFalse(scan('@Test void ok(){assertFalse(worker.isAlive());}'))
        with self.assertRaises(subprocess.CalledProcessError):
            scan('void bad( {')

if __name__ == '__main__':
    unittest.main()
