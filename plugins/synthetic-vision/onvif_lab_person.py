"""Transient adapter for ONVIF Lab: same person detector, deliberately no evidence storage."""


def inspect_lab_person(detector, jpeg, captured_at):
    report = detector.inspect(jpeg, captured_at, lambda _key, _jpeg: None)
    samples = []
    for sample in report['samples']:
        public = {key: sample[key] for key in ('verdict', 'occurredAt')}
        if sample['verdict'] == 'HIT':
            public.update({'box': sample['box'], 'score': sample['score']})
        samples.append(public)
    return {'samples': samples}
