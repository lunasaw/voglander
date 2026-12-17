"""API-01 compare the extraction from this build. The reviewed baseline is never written."""
import copy
import json
import pathlib
import subprocess
import sys
import tempfile
import unittest
from unittest.mock import patch

ROOT = pathlib.Path.cwd()
HERE = ROOT / 'scripts/governance/api'
BASE = HERE / 'baseline.json'
CANDIDATE = ROOT / 'voglander-web/target/api-contract.json'


def load(path):
    def unique(pairs):
        result = dict(pairs)
        if len(result) != len(pairs):
            raise ValueError('duplicate key in ' + str(path))
        return result

    data = json.loads(path.read_text(encoding='utf-8'), object_pairs_hook=unique)
    if data['format'] != 1 or not data['routes'] or not data['schemas'] or not data['errors']:
        raise ValueError('empty or unsupported API inventory ' + str(path))
    if data['routes'].keys() != data['locations'].keys():
        raise ValueError('incomplete API locations ' + str(path))
    return data


def expand(item, schemas):
    if isinstance(item, dict):
        if set(item) == {'ref'} and isinstance(item['ref'], str):
            return expand(schemas[item['ref']], schemas)
        return {k: expand(v, schemas) for k, v in item.items()}
    if isinstance(item, list):
        return [expand(v, schemas) for v in item]
    return item


def changes(before, after, path):
    if json.dumps(before, sort_keys=True) == json.dumps(after, sort_keys=True):
        return
    if isinstance(before, dict) and isinstance(after, dict):
        for key in sorted(before.keys() | after.keys()):
            pos = f'{path}/{key}'
            if key not in after:
                yield 'BLOCK', pos, '删除声明'
            elif key not in before:
                optional = path.endswith('/parameters') and key.startswith(('RequestParam ', 'RequestHeader ')) \
                    and after[key]['required'] is False and 'default' not in after[key] \
                    and not after[key]['annotations'] and after[key]['type'] in ('java.lang.String', 'boolean', 'java.lang.Boolean')
                yield 'EXTEND' if optional else 'BLOCK', pos, '新增可选绑定' if optional else '新增声明需核对兼容性'
            else:
                yield from changes(before[key], after[key], pos)
    else:
        yield 'BLOCK', path, f'{str(before)[:128]} -> {str(after)[:128]}'


def compare(old, new):
    for route in sorted(old['routes'].keys() | new['routes'].keys()):
        if route not in new['routes']:
            yield 'BLOCK', route, '删除路由或更改路径、方法、匹配条件'
            continue
        after = expand(new['routes'][route], new['schemas'])
        if route not in old['routes']:
            yield 'ADD', route, '新增路由，审查匹配优先级及访问控制'
            continue
        before = expand(old['routes'][route], old['schemas'])
        for level, field, detail in changes(before, after, route):
            loc = new['locations'][route]
            yield level, field, f"{loc['module']} {loc['controller']}#{loc['method']} {detail}"
    for group in ('errors', 'eventPayload'):
        for key, item in old[group].items():
            if key not in new[group]:
                yield 'BLOCK', f'{group}/{key}', '删除声明'
            else:
                yield from changes(expand(item, old['schemas']), expand(new[group][key], new['schemas']), f'{group}/{key}')
        for key in sorted(new[group].keys() - old[group].keys()):
            yield 'EXTEND', f'{group}/{key}', '新增声明'
    def global_handlers(doc):
        return sorted(json.dumps(expand(handlers, doc['schemas']), sort_keys=True)
                      for handlers in doc['advice'].values() if handlers)
    if global_handlers(old) != global_handlers(new):
        yield 'BLOCK', 'advice', '全局异常处理声明变化'
    for group in ('callbackCandidates', 'reviewSignals', 'advice'):
        for name in sorted(old[group].keys() | new[group].keys()):
            if old[group].get(name) != new[group].get(name):
                yield 'REVIEW', f'{group}/{name}', '静态候选变化，核对运行行为及权限'


def protect(revision, register=False):
    """Run this copy from the trusted base revision in the candidate checkout."""
    sha = subprocess.check_output(['git', 'rev-parse', '--verify', '--end-of-options', revision + '^{commit}'],
                                  text=True).strip()
    content = subprocess.check_output(['git', 'show', f'{sha}:{BASE.relative_to(ROOT).as_posix()}'])
    if content == BASE.read_bytes():
        if not register:
            return 0
        changeset = list(compare(load(BASE), load(CANDIDATE)))
        if any(level in {'ADD', 'EXTEND'} for level, _, _ in changeset):
            sys.exit('[API-01] 兼容新增须提交本轮提取的完整清单，确保随后删除被检测。')
        return diff()
    if BASE.read_bytes() != CANDIDATE.read_bytes():
        sys.exit('[API-01] 修改后的清单与当轮完整提取不一致')
    with tempfile.TemporaryDirectory() as d:
        previous = pathlib.Path(d) / 'previous.json'
        previous.write_bytes(content)
        return diff(previous)


def diff(previous=BASE):
    old, new = load(previous), load(CANDIDATE)
    blocked = False
    for level, path, message in compare(old, new):
        rule = 'ERR-01' if path.startswith('errors/') else 'API-01'
        print(f'[{rule}] {level} {path} {message}')
        blocked |= level == 'BLOCK'
    print(f"[API-01] {len(new['routes'])} routes, {len(new['schemas'])} schema shapes, {len(new['errors'])} error entries")
    if blocked:
        print('潜在破坏性变化。恢复旧绑定及表示或提交独立决策。docs/development/api-rules.md V22/29/37/38/46/51')
        print('mvn -pl voglander-web -am -Dtest=ApiContractTest -Dsurefire.failIfNoSpecifiedTests=false test')
    return int(blocked)


class Calibration(unittest.TestCase):
    def setUp(self):
        self.old = load(BASE)
        self.new = copy.deepcopy(self.old)
        self.device = next(k for k in self.old['routes'] if '/device/pageListByEntity/' in k)
        self.image = 'GET /api/v1/image-collection-region-rules'

    def levels(self):
        return {level for level, _, _ in compare(self.old, self.new)}

    def test_equivalent_identity(self):
        self.new['locations'][self.device]['controller'] = 'MovedController'
        self.assertEqual(set(), self.levels())

    def test_new_route(self):
        self.new['routes']['GET /calibration'] = self.old['routes'][self.image]
        self.assertEqual({'ADD'}, self.levels())

    def test_protected_registration(self):
        with tempfile.TemporaryDirectory() as tmp:
            base = pathlib.Path(tmp) / 'known.json'
            current = pathlib.Path(tmp) / 'current.json'
            base.write_bytes(BASE.read_bytes())
            added = 'GET /calibration'
            self.new['routes'][added] = self.old['routes'][self.image]
            self.new['locations'][added] = self.old['locations'][self.image]
            current.write_text(json.dumps(self.new))
            previous = base.read_bytes()

            def history(args, **kwargs):
                return '1' * 40 if 'rev-parse' in args else previous

            with patch.dict(globals(), ROOT=base.parent, BASE=base, CANDIDATE=current), \
                    patch.object(subprocess, 'check_output', history), patch('builtins.print'):
                with self.assertRaises(SystemExit):
                    protect('base', register=True)
                base.write_bytes(current.read_bytes())
                self.assertEqual(0, protect('base', register=True))
                previous = base.read_bytes()
                base.write_text(json.dumps(self.old))
                current.write_bytes(base.read_bytes())
                self.assertEqual(1, protect('base', register=True))

    def test_removed_route(self):
        del self.new['routes'][self.device]
        self.assertIn('BLOCK', self.levels())

    def test_parameters(self):
        params = self.new['routes'][self.image]['parameters']
        params['RequestParam extra'] = dict(params['RequestParam after'])
        self.assertEqual({'EXTEND'}, self.levels())
        params['RequestParam limit']['default'] = '51'
        self.assertIn('BLOCK', self.levels())

    def test_optional_primitive_and_validation(self):
        params = self.new['routes'][self.image]['parameters']
        extra = params['RequestParam extra'] = dict(params['RequestParam after'])
        extra['type'] = 'int'
        self.assertIn('BLOCK', self.levels())
        extra['type'] = 'java.lang.String'
        extra['annotations'] = {'jakarta.validation.constraints.NotBlank': {}}
        self.assertIn('BLOCK', self.levels())

    def test_global_handler_removal(self):
        self.new['advice'].clear()
        self.assertIn('BLOCK', self.levels())

    def test_strict_types(self):
        self.new['routes'][self.image]['parameters']['RequestParam after']['required'] = 0
        self.assertIn('BLOCK', self.levels())

    def test_fields(self):
        ref = self.new['routes'][self.device]['parameters']['ModelAttribute']['type']['ref']
        fields = self.new['schemas'][ref]['fields']
        fields['id']['type'] = 'java.lang.String'
        self.assertIn('BLOCK', self.levels())
        del fields['id']
        self.assertIn('BLOCK', self.levels())

    def test_error_code(self):
        self.new['errors']['LOGIN_REQUIRED'][0] += 1
        self.assertIn('BLOCK', self.levels())

    def test_sse(self):
        del self.new['eventPayload']['vision-detected']
        self.assertIn('BLOCK', self.levels())


if __name__ == '__main__':
    if sys.argv[1:] == ['selftest']:
        unittest.main(argv=[sys.argv[0]], verbosity=2)
    elif len(sys.argv) in (3, 4) and sys.argv[1] == 'protect' and sys.argv[3:] in ([], ['--register']):
        sys.exit(protect(sys.argv[2], bool(sys.argv[3:])))
    elif sys.argv[1:] == ['diff']:
        sys.exit(diff())
    else:
        sys.exit('usage: python3 -B scripts/governance/api/check.py diff|selftest|protect <base-sha> [--register]')
