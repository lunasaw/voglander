import importlib.util
from pathlib import Path
import tempfile
import unittest

path = Path(__file__).resolve().parents[1] / 'fast-frontend.py'
spec = importlib.util.spec_from_file_location('fast_frontend', path)
fast = importlib.util.module_from_spec(spec)
spec.loader.exec_module(fast)

class FastFrontendTests(unittest.TestCase):
    def test_rejects_production_or_public_ports(self):
        for project, port in [('voglander', 18180), ('vg-fast-demo', 18080)]:
            with self.subTest(project=project):
                with self.assertRaises(ValueError):
                    fast.validate_target(project, port)
        fast.validate_target('vg-fast-demo', 18180)
        with self.assertRaises(ValueError):
            fast.validate_compose_ports([{'target': 8080, 'published': '18180', 'host_ip': '0.0.0.0'}], 18180)
        fast.validate_compose_ports([{'target': 8080, 'published': '18180', 'host_ip': '127.0.0.1', 'protocol':'tcp'}], 18180)

    def test_only_recreates_frontend(self):
        args = fast.swap_arguments(['docker', 'compose', '-p', 'vg-fast-qa'], '/tmp/overlay.json')
        self.assertEqual(args, ['docker', 'compose', '-p', 'vg-fast-qa', '-f', '/tmp/overlay.json',
                                'up', '-d', '--no-deps', '--no-build', '--pull', 'never', '--force-recreate', 'frontend'])
        self.assertEqual(fast.swap_arguments(['docker', 'compose'], None)[-1], 'frontend')

    def test_artifact_requires_dist_index_and_assets_and_disallows_symlinks(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            with self.assertRaises(ValueError):
                fast.dist_manifest(root)
            (root / 'index.html').write_text('<html><body>fixture</body></html>')
            (root / 'assets').mkdir()
            (root / 'assets' / 'index.js').write_text('console.log("fixture")')
            first = fast.dist_manifest(root)
            (root / 'assets' / 'index.js').write_text('console.log("different")')
            self.assertNotEqual(fast.dist_manifest(root)[0], first[0])
            (root / 'link').symlink_to(root / 'index.html')
            with self.assertRaises(ValueError):
                fast.dist_manifest(root)

    def test_overlay_is_single_read_only_mount_and_never_mounts_other_services(self):
        result = fast.frontend_overlay(Path('/tmp/app-dist'))
        self.assertEqual(list(result['services']), ['frontend'])
        volume, = result['services']['frontend']['volumes']
        self.assertEqual(volume, {'type': 'bind', 'source': '/tmp/app-dist',
            'target': '/usr/share/nginx/html', 'read_only': True, 'bind': {'create_host_path': False}})

class LiveGatesTests(unittest.TestCase):
    def test_remote_docker_rejected(self):
        def command(args):
            return 'remote' if args[-1] == 'show' else '[{"Endpoints":{"docker":{"Host":"ssh://remote"}}}]'
        with self.assertRaisesRegex(ValueError, 'local Unix-socket'):
            fast.local_docker(command)

    def test_wrong_live_project_is_rejected(self):
        def command(args):
            if 'inspect' not in args:
                return 'a' * 64
            return '[{"Config":{"Labels":{"com.docker.compose.project":"voglander"}},"State":{"Running":true}}]'
        with self.assertRaisesRegex(ValueError, 'labels'):
            fast.inspect_frontend(['docker'], ['docker','compose'], Path('/tmp/stock'), 'vg-fast-qa', 18180, command)

    def test_all_published_ports_are_isolated(self):
        fast.validate_isolated_ports({'media': {'ports':[{'host_ip':'127.0.0.1','published':'5060'}]},
                                      'redis': {'network_mode':'service:media'}})
        for service in [{'network_mode':'host'}, {'ports':[{'host_ip':'127.0.0.1','published':'18080'}]},
                        {'ports':[{'host_ip':'0.0.0.0','published':'5060'}]}]:
            with self.assertRaises(ValueError):
                fast.validate_isolated_ports({'media':service})

    def test_actual_read_only_mount_must_match_artifact(self):
        container = {'Mounts': [{'Destination':fast.HTML_ROOT, 'Type':'bind','RW':False,'Source':'/private/path'}]}
        fast.verify_actual_mount(container, Path('/private/path'))
        for expected in [None, Path('/wrong/path')]:
            with self.assertRaises(ValueError):
                fast.verify_actual_mount(container, expected)

    def test_artifact_is_copied_not_mounted_from_mutable_build_dir(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            source = root / 'build'
            source.mkdir()
            (source / 'index.html').write_text('<html>before</html>')
            (source / 'main.js').write_text('before')
            manifest = fast.dist_manifest(source)
            snapshot = fast.install_snapshot(source, root / 'store', *manifest)
            self.assertEqual(snapshot.name, manifest[0])
            self.assertEqual(fast.install_snapshot(source, root / 'store', *manifest), snapshot)
            (source / 'main.js').write_text('after')
            self.assertEqual((snapshot / 'main.js').read_text(), 'before')
            # Permit the temporary fixture's controlled cleanup on non-root systems.
            snapshot.chmod(0o755)


if __name__ == '__main__':
    unittest.main()
