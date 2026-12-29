# macOS MPS Ultralytics worker

The Runtime can run the trusted `lunasaw.yolo-person` worker with Apple's MPS
backend. The worker process receives the model path only from application
configuration. A job cannot provide a path or URL. Before loading the model,
the worker checks that the configured file is not a symlink and that its SHA-256
matches the trusted plugin pin.

Example configuration for an Apple Silicon development host is:

```yaml
voglander:
  vision-runtime:
    enabled: true
    python:
      enabled: true
      transport: uds
      socket: /path/to/voglander/vision-runtime.sock
      python-executable: /path/to/venv/bin/python
      worker-script: /path/to/voglander/plugins/vision-runtime/realtime_worker.py
      profile: py311-mps-yolo-pose
      accelerator: mps
      model-path: /path/to/models/yolo26n-pose.pt
```

The trusted catalog entry must use profile `py311-mps-yolo-pose` and the exact
SHA-256 of `model-path`. The worker reports the selected profile, accelerator
and model filename in the runtime response.

The protocol and worker tests can be run offline with:

```bash
export TMPDIR=/private/tmp
/tmp/voglander-python-tests-20261229/bin/python -B -m unittest \
  discover -s plugins/vision-runtime/tests -p 'test_*.py'
```

For a real MPS smoke, use `yolo/yolo26n-pose.pt` and an image containing a
person. The deterministic simulator materials are useful for transport and
asset checks, but contain no person and should return `hasPerson=false`.
