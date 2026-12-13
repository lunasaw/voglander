"""Summarize the seven production modules and the tests that actually ran."""
import sys
from pathlib import Path
from xml.etree import ElementTree as ET


def summarize(xml, reports):
    counters = ET.parse(xml).getroot()
    modules = {g.get('name') for g in counters.findall('group') if g.find('package') is not None}
    expected = {'voglander-' + m for m in ('client', 'common', 'integration', 'manager', 'repository', 'service', 'web')}
    if modules != expected:
        raise ValueError(f'Unexpected JaCoCo module set: {sorted(modules)}')
    results = {'tests': 0, 'skipped': 0, 'failures': 0, 'errors': 0}
    files = [file for folder in reports for file in folder.glob('TEST-*.xml')]
    expected_sip = {f.stem for f in Path('voglander-web/src/test/java/io/github/lunasaw/voglander/e2e').rglob('*Test*.java')
                    if f.stem.endswith(('Test', 'Tests')) and f.stem != 'BaseE2eTest'}
    executed_sip = set()
    for file in files:
        suite = ET.parse(file).getroot()
        if '.voglander.e2e.' in suite.attrib['name'] and int(suite.attrib['tests']) > int(suite.attrib['skipped']):
            executed_sip.add(suite.attrib['name'].split('.')[-1])
        for key in results:
            results[key] += int(suite.attrib[key])
    if not expected_sip or not expected_sip <= executed_sip:
        raise ValueError(f'Missing SIP test classes: {sorted(expected_sip - executed_sip)}')
    print('Surefire', results)
    if results['failures'] or results['errors'] or results['tests'] <= results['skipped']:
        raise ValueError('No successful test run')
    for kind in ('LINE', 'BRANCH'):
        counter = counters.find(f"counter[@type='{kind}']")
        hit = int(counter.attrib['covered'])
        if hit <= 0:
            raise ValueError(f'No {kind} execution data')
        total = hit + int(counter.attrib['missed'])
        print(f'{kind} {hit}/{total} ({hit/total:.2%})')


if __name__ == '__main__':
    summarize(Path(sys.argv[1]), [Path(p) for p in sys.argv[2:]])
