"""Compare isolated, same-input MVC runs at two Git revisions. No live application or external database."""
import argparse
import hashlib
import json
import os
from pathlib import Path
import shutil
import subprocess
import tempfile
from xml.etree import ElementTree
import zipfile

HERE = Path(__file__).resolve().parent
ROOT = HERE.parents[2]
TEST = Path('voglander-web/src/test/java/io/github/lunasaw/voglander/governance')
PIN = Path('scripts/governance/api/runtime-digests.json')


def require(ok, reason):
    if not ok:
        raise ValueError('[API-01] ' + reason)


def approved(path):
    if path is None:
        print('[API-01] V51 approved JSON not verified. Only bodyless and non-JSON probes will run.')
        return None
    handoff = json.loads(path.read_text())
    entries = [e for e in handoff['scenarios'] if e['scenario'] == 'V51-ack-valid']
    require(len(entries) == 1, 'missing or duplicate V51-ack-valid scenario')
    item = entries[0]
    require(all(item[k] for k in ('project', 'branch', 'endpoint', 'case', 'version')), 'missing Apifox provenance')
    front, back = (path.parent / item[k] for k in ('frontend', 'backend'))
    payload = back.read_bytes()
    require(not front.samefile(back) and payload and front.read_bytes() == payload and
            hashlib.sha256(payload).hexdigest() == item['sha256'], 'unmatched Apifox inputs')
    return payload


def replay(revision, payload):
    sha = subprocess.check_output(['git', 'rev-parse', '--verify', '--end-of-options', revision + '^{commit}'],
                                  cwd=ROOT, text=True).strip()
    with tempfile.TemporaryDirectory() as tmp:
        checkout = Path(tmp) / 'tree'
        zip_path = Path(tmp) / 'input.zip'
        subprocess.run(['git', 'archive', '--format=zip', '-o', str(zip_path), sha], cwd=ROOT, check=True)
        with zipfile.ZipFile(zip_path) as archive:
            archive.extractall(checkout)
        (checkout / TEST).mkdir(parents=True, exist_ok=True)
        for f in ('ApiRuntimeProbeTest.java', 'ContractTypes.java'):
            shutil.copyfile(ROOT / TEST / f, checkout / TEST / f)
        (checkout / PIN).parent.mkdir(parents=True, exist_ok=True)
        shutil.copyfile(ROOT / PIN, checkout / PIN)
        target = checkout / 'voglander-web/target'
        target.mkdir(exist_ok=True)
        args = []
        if payload:
            (target / 'approved-ack.bin').write_bytes(payload)
            args.append('-Dapi.apifox.sha256=' + hashlib.sha256(payload).hexdigest())
        subprocess.run(['mvn', '-B', '-ntp', '-pl', 'voglander-web', '-am', '-Djacoco.skip=true',
                        '-Dsurefire.failIfNoSpecifiedTests=false', '-Dtest=ApiRuntimeProbeTest#replay', *args, 'test'],
                       env=dict(os.environ, TZ='UTC'), cwd=checkout, check=True)
        fqcn = 'io.github.lunasaw.voglander.governance.ApiRuntimeProbeTest'
        xml = ElementTree.parse(target / f'surefire-reports/TEST-{fqcn}.xml').getroot()
        require([int(xml.attrib[k]) for k in ('tests', 'skipped', 'errors', 'failures')] == [1, 0, 0, 0]
                and [(c.get('classname'), c.get('name')) for c in xml.findall('testcase')] == [(fqcn, 'replay')],
                'wrong or skipped replay method')
        evidence = json.loads((target / 'api-runtime.json').read_bytes())
        require(set(evidence) == set(json.loads((ROOT / PIN).read_bytes())) | ({'V51-approved'} if payload else set()),
                'incomplete replay')
        print('[API-01]', sha, len(evidence), 'scenarios')
        return evidence


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('original')
    parser.add_argument('candidate')
    parser.add_argument('--handoff', type=Path)
    options = parser.parse_args()
    body = approved(options.handoff)
    old, new = (replay(r, body) for r in (options.original, options.candidate))
    require(old == new, 'runtime mismatch ' + ', '.join(k for k in old if old[k] != new[k]))
    print('[API-01] runtime comparison passed:', ', '.join(sorted(old)))
