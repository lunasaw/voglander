# Vision v1 static contract

This component checks a platform-owned, immutable, local ZIP. It does not extract
the archive, run Python, resolve dependencies, authorize artifacts, test a model or
grant publication. Do not pass the original archive to an independent extractor:
materialize using a trusted routine that checks the identical bundle SHA-256 and
copies only regular members with the verified paths/digests into a private empty
directory. Only reviewed code and admitted package bytes can reach the runner.
Conda package internals, activation hooks, ABI, package licensing, GPU execution and
provenance authorization require separate runner/release gates. Remote/local
external references are not accepted by this first implementation.

Use Python 3.11+ with PyYAML and jsonschema. Run from the repository root:

```sh
PYTHONDONTWRITEBYTECODE=1 python -m unittest discover -s plugins/vision-runtime/tests
```

- Strict UTF-8 metadata. ZIP names use portable ASCII, forward slashes, no reserved
  device names, no links/ZIP extra records, and only stored or deflated members.
  For Info-ZIP use `zip -X` to drop extra fields; payload limits are intentional.
- `checksums.sha256`: lowercase hex, two spaces, archive-root-relative member name,
  one row per regular member except this file. Every manifest path is relative to
  the archive root. App modules are `app.*` and resolve to corresponding `.py`.
  Model and data declarations use approved suffixes in `models/` or `assets/`;
  positive/negative footage and expected JSON live in `samples/`, with detector
  schema JSON in `schemas/`. These declarations cannot bypass the global ban on
  Docker/build/installer/activation paths. Suffix verification is not model admission.
- Each profile supplies separate local dependency intent, Conda lock, local explicit
  list (first line `@EXPLICIT`, then archive-root-relative Conda package names),
  pip hash lock, and JSON package index (`[{ "path": "...", "sha256": "..." }]`).
  The submitted Conda lock is an offline projection, not a raw `conda-lock`
  resolver output: `{version: 1, packages: [{path: "...", sha256: "..."}]}`.
  Prepare it by solving outside this importer, selecting/downloading the approved
  artifacts for one target subdir in a trusted build process, then recording their
  bundle-relative local paths and SHA256. Keep the original resolver lock as
  separate audit evidence. The projection, explicit paths, actual artifacts and
  installable package index must agree exactly; an empty pip lock
  corresponds to an empty wheelhouse. No install hooks or installer input is run
  here. Do not interpret the checked author-supplied Conda lock as an installation
  command; construct installation arguments from the verified index.
- `validate_bundle()` returns checked manifest, archive digest, file digests and
  per-profile artifact digests. `validate_job()` verifies the platform job envelope
  but does not validate tenancy or the detector-specific parameters. `validate_event()`
  also binds envelope source/type to caller-supplied authenticated execution and
  detector; event authorization, schema-specific result validation, evidence token
  checks and deduplication belong to the ingest layer.
