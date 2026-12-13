import copy
import json
from pathlib import Path
from tempfile import TemporaryDirectory
import unittest

from inventory import mappings
from summary import summarize


class Gates(unittest.TestCase):
    def test_incomplete_startup_is_not_an_inventory(self):
        log = "3 mappings in 'requestMappingHandlerMapping'\n\t{GET [/a || /b]}: handler"
        self.assertIsNone(mappings(log))
        log += '\n\t{ [/error]}: framework\n\t{ [/disabled/**]}: fallback'
        self.assertEqual(mappings(log), {'GET /a', 'GET /b', 'ANY /disabled/**'})

    def test_incomplete_or_mixed_runs_fail(self):
        main = dict(allSuites=True, passed=True, commit='commit', jarSHA256='sha',
                    totals=dict(groupCount=163, requests=2139, assertions=6953, failures=0, failedSteps=0))
        def extension(groups, requests, assertions):
            return dict(source='commit', artifact='sha', groups=list(range(groups)), requests=requests,
                        assertions=assertions, failedAssertions=0, failedSteps=[], providerLedgerExact=True)
        batches = dict(main=main, map=extension(4, 79, 211), edge=extension(2, 25, 78))
        with TemporaryDirectory() as tmp:
            def run(data):
                for name, batch in data.items():
                    path = Path(tmp) / name
                    path.mkdir(exist_ok=True)
                    (path / 'summary.json').write_text(json.dumps(batch))
                return summarize(Path(tmp), 'commit', 'sha')
            self.assertEqual(run(batches)['assertions'], 7242)
            for name, key, value in [('main', 'allSuites', False), ('main', 'passed', False),
                                      ('map', 'requests', 78), ('edge', 'artifact', 'stale'),
                                      ('edge', 'failedSteps', [1]), ('map', 'source', 'stale')]:
                with self.subTest(name=name, key=key):
                    invalid = copy.deepcopy(batches)
                    invalid[name][key] = value
                    self.assertRaises(ValueError, run, invalid)


if __name__ == '__main__':
    unittest.main()
