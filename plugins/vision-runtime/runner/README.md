# Isolated Linux vision plug-in release runner

This component builds a **disposable** offline Conda prefix and runs a reviewed CPU self-test. It does not accept ZIPs, user URLs/commands, active media or events, or publish a release. GPU execution is not supported. A successful self-test is one gate, not a replacement for artifact and model review, signed publishing, or application acceptance.

## Control-plane contract

1. Validate the archive and tenant ownership using the separate bundle contract. An authorized platform materializer makes an immutable private directory containing the validated normal files. Never execute archive content while materializing it. This runner opens only local indexed files, rejects links/special files/traversal, and rehashes every byte when copying into private staging.
2. Provide JSON keys `bundleSha256`, `profileId`, `manifest`, `files`, `profileArtifacts`. Carry VerifiedBundle.sha256 to bundleSha256; files and manifest are passed as verified; profileArtifacts is VerifiedBundle.profile_artifacts[profileId], containing Conda/wheel files only. Both maps are root-relative path → lowercase SHA-256. No arbitrary reference, executable or URL is accepted.
3. A platform reviewer configures `approvedPlans: {canonicalPlanSha256: bundleSha256}` and `baseProfiles: {baseProfile: {image: "preloaded pinned OCI ref@sha256:...", dependencies: [approved SHA-256 values]}}`. Compute the plan hash with `sha_json(plan)` in this module: UTF-8, sorted JSON keys, compact separators. The review authorizes the exact application and self-test files, not only an untrusted author's chosen expected result. Inspect Conda package post-link/activation code before approving each dependency digest. Production policy and plan are local service-owned documents, not fields accepted from an HTTP/tenant request.

Only the validated explicit local lock and wheels are installed. Environment intent and original Conda lock are audited at intake and never executed. Conda can run scripts embedded in **approved dependency artifacts**, so both installation and self-test run in the narrow sandbox. ZIP installation scripts, activation, a mutable host Python environment, solving/download fallback, and registry pulls are forbidden.

## Host prerequisites and command

- Use a dedicated non-root Linux x86-64 account, local `/usr/bin/podman`, cgroup v2 with delegated CPU/memory/pids, an approved OCI runtime, and an already imported, reviewed, platform-manifest-digest-pinned OCI image. It must provide a trusted Conda supporting `--no-plugins` at `/opt/conda/bin/conda`. The explicit lock must provide Python and pip even when wheel installation is empty.
- Provide a private `XDG_RUNTIME_DIR`; the account home is taken from its passwd entry. Under `$HOME/.config/containers` create a regular, **empty** `mounts.conf` to override the distribution's rootless host mounts. Put the following exact content with final newline in `voglander-runner.conf`. Both files must be owned by root or the service uid and not writable by group/others.

  ```toml
  [containers]
  volumes=[]
  devices=[]
  env=[]
  [engine]
  events_logger="none"
  ```

- Provision a dedicated owner-mode-0700 tmpfs **mount point** with `nodev,nosuid`, permit execution for the isolated prefix, and bound it to at most 4 GiB. A subdirectory of shared `/tmp` or `/dev/shm` is not equivalent. The runner needs no elevated privileges to use the prepared mount; budget worker concurrency against storage and memory. Runtime copy limits are 4,096 files, 512 MiB per file and 1 GiB total.

  ```sh
  python3 -I plugins/vision-runtime/runner/offline_runner.py \
    --policy /etc/voglander/vision/runner-policy.json \
    --plan /run/voglander/approved-plan.json \
    --bundle-root /var/lib/voglander/validated-bundle \
    --scratch-mount /run/voglander-vision-scratch
  ```

## Stages and return contract

The runner generates local file URIs from the approved explicit lock, creates a fresh prefix/cache, installs already-verified wheels with hashes and runs pip check. Each stage is a separate one-use rootless container: empty trusted hook directory, pulled images prohibited, no host socket, no network, no devices, no capabilities, no privilege escalation, read-only root and bounded CPU/RAM/PIDs/output/time. Actual created settings are checked before start for an isolated network and the exact allowed mounts. Input is read-only; self-test gets only the same read-only input and the read-only resulting prefix, not the writable build cache.

Self-test runs the reviewed dotted app module with `--positive` and `--negative` fixture paths. It emits one JSON document with a nonempty positive array and empty negative array. The output must match the reviewed expected JSON after canonical hashing. Any mismatch, resource/preflight failure, timeout, or failed cleanup rejects the attempt. Quarantine a worker when removal cannot be confirmed.

Success includes approved digests and the comparison checksum, not raw plug-in output or credentials. The disposable prefix/cache is removed. `published:false` is deliberate; signing/publishing a durable OCI artifact, archival evidence, real job execution and media leases belong to other components. No silent CPU fallback: CUDA returns `GPU_NOT_VERIFIED`.

## Verification

```sh
PYTHONDONTWRITEBYTECODE=1 python3 -m unittest discover -s plugins/vision-runtime/runner/tests -v
```

The tests cover approval, staged hashes, link rejection, URL/lock abuse, checked isolation, denied GPU fallback, cleanup and failure handling. They run the **reviewed repository synthetic positive/negative Python fixture** directly; the fake engine tests do not install Conda or verify a native container. This small logic fixture is not a model inference claim. Before enabling deployment, build and self-test twice on an authorized isolated Linux worker with real approved packages and a preloaded pinned image; record installer/runtime versions, isolation/namespace/mount and cgroup checks, cleanup, and measured results. CUDA requires a separately reviewed worker and real authorized compatibility verification.

References: [Podman run](https://docs.podman.io/en/stable/markdown/podman-run.1.html), [Podman global configuration](https://docs.podman.io/en/stable/markdown/podman.1.html), [Conda create](https://docs.conda.io/projects/conda/en/stable/commands/create.html), [pip secure installs](https://pip.pypa.io/en/stable/topics/secure-installs/).
