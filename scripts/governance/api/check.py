"""API-01 compare the extraction from this build. The reviewed baseline is never written."""
import copy
import hashlib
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


# API-01 decision for #287. Fingerprint both fully expanded routes together,
# including non-body parameters, response and annotations. Only this forward
# transition can be registered. After registration the old digest cannot match.
MENU_WRITES = ('POST /system/menu', 'PUT /system/menu/{id}')
MENU_TRANSITION = (
    '3b7e3077183cf36f27ed27db396a02d8a86104572b4bdc90080da7d012dca5ac',
    'b7012ef6caadb6fd5e1ba833f80775ac5d7c56f5b0024a0aeece31f5d45a1c77',
)


def menu_signature(doc):
    routes = {key: expand(doc['routes'].get(key), doc['schemas']) for key in MENU_WRITES}
    payload = json.dumps(routes, ensure_ascii=False, sort_keys=True, separators=(',', ':'))
    return hashlib.sha256(payload.encode('utf-8')).hexdigest()


# API-01 explicit retirement decision for built-in Protocol Lab (replaced by standalone device-simulator).
# Fingerprint all 41 expanded Lab routes together. Only the atomic removal of all 41 routes
# from the exact pre-retirement snapshot is permitted; after registration the old digest cannot match.
PROTOCOL_LAB_RETIRED_ROUTES = (
    'DELETE /api/v1/onvif/lab/device-recording/playback/{stream}',
    'DELETE /api/v1/onvif/lab/server',
    'DELETE /api/v1/onvif/lab/server/preview/{stream}',
    'GET /api/v1/lab/client/commands/status',
    'GET /api/v1/lab/client/config',
    'GET /api/v1/lab/client/platform/media.flv',
    'GET /api/v1/lab/client/platform/timeline',
    'GET /api/v1/lab/client/push/config',
    'GET /api/v1/lab/client/push/status',
    'GET /api/v1/onvif/lab/cloud-recording',
    'GET /api/v1/onvif/lab/cloud-recording/clips',
    'GET /api/v1/onvif/lab/person',
    'GET /api/v1/onvif/lab/server',
    'GET /business-settings/protocol-lab',
    'GET /business-settings/protocol-lab/access',
    'POST /api/v1/lab/client/alarm/push',
    'POST /api/v1/lab/client/catalog/push',
    'POST /api/v1/lab/client/device-info/push',
    'POST /api/v1/lab/client/keepalive',
    'POST /api/v1/lab/client/keepalive/auto',
    'POST /api/v1/lab/client/platform/command',
    'POST /api/v1/lab/client/push/config',
    'POST /api/v1/lab/client/push/start',
    'POST /api/v1/lab/client/push/stop',
    'POST /api/v1/lab/client/register',
    'POST /api/v1/lab/client/unregister',
    'POST /api/v1/onvif/lab/client',
    'POST /api/v1/onvif/lab/client/verify-controls',
    'POST /api/v1/onvif/lab/cloud-recording/grant',
    'POST /api/v1/onvif/lab/cloud-recording/start',
    'POST /api/v1/onvif/lab/cloud-recording/stop',
    'POST /api/v1/onvif/lab/device-recording/capabilities',
    'POST /api/v1/onvif/lab/device-recording/jobs',
    'POST /api/v1/onvif/lab/device-recording/jobs/state',
    'POST /api/v1/onvif/lab/device-recording/playback',
    'POST /api/v1/onvif/lab/device-recording/search',
    'POST /api/v1/onvif/lab/person',
    'POST /api/v1/onvif/lab/server',
    'POST /api/v1/onvif/lab/server/preview/{lane}',
    'PUT /api/v1/onvif/lab/device-recording/jobs/mode',
    'PUT /business-settings/protocol-lab',
)
PROTOCOL_LAB_RETIREMENT_OLD_DIGEST = (
    '7d26d9e34f4c03f576be9c76085881a05300ec13c5ff8866ceca68f8d8dae802'
)


CONTRACT_TYPES_CACHE_FIX = (
    'f966349da6f10e138391a55945de0bf3b1a18896d90d27a2f3d1e40f745689af',
    'aa3ad808f62a1c4a77e09f89fb9e37a8197e953e95a4db4a5791e33195b7e7f4',
)


def document_signature(doc):
    payload = json.dumps(doc, ensure_ascii=False, sort_keys=True, separators=(',', ':'))
    return hashlib.sha256(payload.encode('utf-8')).hexdigest()


def protocol_lab_signature(doc):
    routes = {key: expand(doc['routes'].get(key), doc['schemas']) for key in PROTOCOL_LAB_RETIRED_ROUTES}
    payload = json.dumps(routes, ensure_ascii=False, sort_keys=True, separators=(',', ':'))
    return hashlib.sha256(payload.encode('utf-8')).hexdigest()


def compare(old, new):
    if (document_signature(old), document_signature(new)) == CONTRACT_TYPES_CACHE_FIX:
        yield 'EXTEND', 'ContractTypes', '已核准的 ContractTypes Jackson MapType 缓存修复基线校准（仅恢复 ResponseEntity<AjaxResult<T>> 真实声明类型）'
        return
    menu_migration = (menu_signature(old), menu_signature(new)) == MENU_TRANSITION
    protocol_lab_retirement = (
        protocol_lab_signature(old) == PROTOCOL_LAB_RETIREMENT_OLD_DIGEST
        and all(route not in new['routes'] for route in PROTOCOL_LAB_RETIRED_ROUTES)
    )
    for route in sorted(old['routes'].keys() | new['routes'].keys()):
        if route not in new['routes']:
            if protocol_lab_retirement and route in PROTOCOL_LAB_RETIRED_ROUTES:
                yield 'EXTEND', route, '已核准的协议实验室路由退役，须登记完整清单'
            else:
                yield 'BLOCK', route, '删除路由或更改路径、方法、匹配条件'
            continue
        after = expand(new['routes'][route], new['schemas'])
        if route not in old['routes']:
            yield 'ADD', route, '新增路由，审查匹配优先级及访问控制'
            continue
        before = expand(old['routes'][route], old['schemas'])
        for level, field, detail in changes(before, after, route):
            loc = new['locations'][route]
            if menu_migration and route in MENU_WRITES and field.startswith(route + '/parameters/RequestBody/type/fields/'):
                level, detail = 'EXTEND', '已核准的菜单请求迁移 #287，须登记完整清单'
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

    def test_menu_write_decision_is_atomic_and_one_way(self):
        post, put = 'POST /system/menu', 'PUT /system/menu/{id}'
        for route in (post, put):
            before = expand(self.old['routes'][route], self.old['schemas'])
            self.old['routes'][route] = before
            fields = before['parameters']['RequestBody']['type']['fields']
            fields.pop('status', None)
            fields['meta']['annotations'].clear()
            fields['meta']['type']['fields']['title']['annotations'].clear()

            after = self.new['routes'][route] = copy.deepcopy(before)
            fields = after['parameters']['RequestBody']['type']['fields']
            fields['status'] = {'type': 'java.lang.Integer', 'required': False, 'annotations': {
                'jakarta.validation.constraints.' + rule: {'value': n, 'message': '菜单状态只能为0或1'}
                for rule, n in [('Min', 0), ('Max', 1)]}}
            fields['meta']['annotations'] = {
                'jakarta.validation.Valid': {},
                'jakarta.validation.constraints.NotNull': {'message': '菜单元数据不能为空'}}
            fields['meta']['type']['fields']['title']['annotations'] = {
                'jakarta.validation.constraints.NotBlank': {'message': '菜单标题不能为空'}}
        self.assertEqual(['EXTEND'] * 8, [level for level, _, _ in compare(self.old, self.new)])
        self.assertIn('BLOCK', {level for level, _, _ in compare(self.new, self.old)})
        reviewed = self.new['routes'][put]
        self.new['routes'][put] = self.old['routes'][put]
        self.assertEqual({'BLOCK'}, self.levels())
        for key in ('required', 'type', 'range', 'title', 'other'):
            with self.subTest(key=key):
                candidate = self.new['routes'][put] = copy.deepcopy(reviewed)
                fields = candidate['parameters']['RequestBody']['type']['fields']
                if key == 'range':
                    fields['status']['annotations']['jakarta.validation.constraints.Max']['value'] = 2
                elif key == 'title':
                    fields['meta']['type']['fields']['title']['annotations'].clear()
                elif key == 'other':
                    fields['pid']['type'] = 'java.lang.Long'
                else:
                    fields['status'][key] = True if key == 'required' else 'java.lang.String'
                self.assertEqual({'BLOCK'}, self.levels())
        self.new['routes'][put] = reviewed
        self.new['errors']['LOGIN_REQUIRED'][0] += 1
        self.assertEqual({'EXTEND', 'BLOCK'}, self.levels())

    def test_protocol_lab_retirement_decision_is_atomic_and_one_way(self):
        for route in PROTOCOL_LAB_RETIRED_ROUTES:
            del self.new['routes'][route]
            del self.new['locations'][route]
        self.assertEqual(['EXTEND'] * len(PROTOCOL_LAB_RETIRED_ROUTES),
                         [level for level, _, _ in compare(self.old, self.new)])
        # Removing any non-approved production route alongside the 41 Lab routes still blocks.
        extra_removed = copy.deepcopy(self.new)
        del extra_removed['routes'][self.device]
        del extra_removed['locations'][self.device]
        self.assertIn('BLOCK', {level for level, _, _ in compare(self.old, extra_removed)})
        # Partial retirement (leaving one Lab route behind) blocks.
        partial = copy.deepcopy(self.new)
        kept = PROTOCOL_LAB_RETIRED_ROUTES[0]
        partial['routes'][kept] = self.old['routes'][kept]
        partial['locations'][kept] = self.old['locations'][kept]
        self.assertEqual({'BLOCK'}, {level for level, _, _ in compare(self.old, partial)})
        # Once registered, removing another route cannot match the pre-retirement digest.
        post = copy.deepcopy(self.new)
        del post['routes'][self.device]
        del post['locations'][self.device]
        self.assertIn('BLOCK', {level for level, _, _ in compare(self.new, post)})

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
