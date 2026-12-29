"""Offline checks for the SDK that supplies the cascade APIs in backend CI."""
from pathlib import Path
from tempfile import TemporaryDirectory
import unittest
from unittest.mock import patch

import prepare_sip


class SipSdk(unittest.TestCase):
    def setUp(self):
        work = TemporaryDirectory()
        self.addCleanup(work.cleanup)
        self.root = Path(work.name)
        self.local = self.root / 'cache'
        self.pom = self.root / 'pom.xml'
        self.pom.write_text('<project><version>1.8.14</version></project>')

    def test_pinned_build_and_isolated_repository(self):
        self.assertRegex(prepare_sip.REVISION, r'^[0-9a-f]{40}$')
        with patch('prepare_sip.subprocess.run') as run, \
                patch('prepare_sip.subprocess.check_output', return_value=prepare_sip.REVISION + '\n'):
            prepare_sip.install(self.root, self.local)
        fetch = run.call_args_list[1].args[0]
        self.assertEqual(fetch[-2:], ('https://github.com/lunasaw/gb28181-proxy.git', prepare_sip.REVISION))
        self.assertTrue(all(c.kwargs == {'cwd': self.root, 'check': True} for c in run.call_args_list))
        args = run.call_args.args[0]
        self.assertEqual((args[0], args[-1]), ('mvn', 'install'))
        self.assertIn('-Dmaven.repo.local=' + str(self.local), args)
        modules = args[args.index('-pl') + 1].split(',')
        self.assertIn('sip-gb28181/gb28181-client', modules)
        self.assertIn('sip-gb28181/gb28181-server', modules)
        self.assertIn('sip-gateway/sip-gateway-spring-boot-starter', modules)
        self.assertIn('sip-gateway/sip-gateway-bom', modules)
        self.assertIn('-am', args)

    def test_rejects_unexpected_revision_or_incompatible_version(self):
        for revision, reason in [('0' * 40, 'revision'), (prepare_sip.REVISION, 'versions')]:
            with self.subTest(reason=reason), patch('prepare_sip.subprocess.run') as run, \
                    patch('prepare_sip.subprocess.check_output', return_value=revision):
                if reason == 'versions':
                    self.pom.write_text('<project><version>0.0.0</version></project>')
                with self.assertRaisesRegex(ValueError, reason):
                    prepare_sip.install(self.root, self.local)
                self.assertNotIn('mvn', [c.args[0][0] for c in run.call_args_list])
