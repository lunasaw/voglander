"""Observe execution order and field types in disposable Newman result summarizers."""
from pathlib import Path
import re
import sys

ROOT = Path(__file__).resolve().parent
MARKERS = {
    'const executions = run.executions.map((x, i) => ({': 'x',
    'return {code,step:i+1,': 'e',
    'const item={step:i+1,': 'x',
}


def instrument(source):
    if ('observedShape:' in source or 'observedExecution:' in source
            or sum(source.count(key) for key in MARKERS) != 1):
        raise ValueError('Unsupported or already instrumented result summarizer')
    marker, variable = next((key, v) for key, v in MARKERS.items() if key in source)
    updated = source.replace(marker, marker + f'\n  observedShape: recordShape287({variable}),'
                             f'\n  observedExecution: recordOrder287({variable}),')
    return updated + '\n' + (ROOT / 'shape.cjs').read_text()


def select_node(work, image):
    """Select a locally resolved image by digest only for disposable launch scripts."""
    if not re.fullmatch('sha256:[0-9a-f]{64}', image) or work.resolve().is_relative_to(ROOT / 'kits'):
        raise ValueError('Require a disposable kit and a local Node image ID')
    count = 0
    for path in work.glob('*.sh'):
        if path.is_symlink():
            raise ValueError('Unexpected symlink in kit')
        source = path.read_text()
        if 'node:24-bookworm-slim' in source:
            path.write_text(source.replace('node:24-bookworm-slim', image))
            count += 1
    return count


def capture_kit(work):
    path = work / ('run.cjs' if work.name.startswith('onvif') else 'summarize.cjs')
    if path.is_symlink() or path.resolve().is_relative_to(ROOT / 'kits'):
        raise ValueError('Require a disposable copy of the kit')
    path.write_text(instrument(path.read_text()))


if __name__ == '__main__':
    source = {'map': 'summarize.cjs', 'edge': 'run.cjs'}
    stage, filename = sys.argv[1:]
    original = ROOT.parent / stage / source[stage]
    with Path(filename).open('x') as output:
        output.write(instrument(original.read_text()))
