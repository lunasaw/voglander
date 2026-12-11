# Local ZLM process identity experiment

This is a manual isolated Linux test, not a running Voglander feature.
No production route, startup config, media operation endpoint, attestation
key, terminal proof, or lease release is included. Do not deploy the
prototype. It issues only a read-only local stock ZLM configuration request
to validate the process-owned connection, and discloses no raw config,
OS process identifiers or management secret to the TLS caller.

Run with Python 3.9+ on Linux with pidfd_open, same-UID visibility of the
direct child’s procfs descriptors in the current container namespace, and
OpenSSL. No elevated user, host /proc mount, host PID namespace, Docker socket,
or Kubernetes service privileges are required. Missing probes fail closed.
Use a trusted copy of a stock MediaServer binary, never a production process.
Any dynamically required libraries must be available to that binary.

    python scripts/cascade-e2e/node-generation/verify.py --zlm-bin /absolute/path/to/MediaServer

The harness creates an ephemeral private workspace, test certificates, discrete
loopback backend/TLS ports and a foreground ZLM child. It never binds 18080 or
18949, reads real devices, or connects to a resident service. Verify a
boot-stable random generation which changes when the child is reaped and
restarted, mutual TLS with the correct pinned peer, mismatched and missing
certificates, wrong site, expired/future challenge and nonce replay, dead
process, unobservable procfs, and an unrelated listener while the legit
target is still alive. Preflight must reject the unrelated listener before
sending any HTTP bytes. Only report success if the script exits zero.
All submitted credentials and keys exist only inside the temporary directory.
The TLS response is live, not a separately signed audit record. Replay
protection is bounded within the surviving supervisor process. A production
protocol also needs issuer/session epoch and a fenced command boundary.

The identity is associated with the actual HTTP connection, not mere PID or
endpoint reachability. Before sending any HTTP or secret, and again before
returning a proof, the supervisor checks pidfd liveness and the exact inverse
TCP four-tuple against an established socket inode found in the directly
supervised child's own fd table. A child-observation failure, endpoint swap
or absent peer produces UNKNOWN, not a new generation or empty-stream claim.

Even genuine child identity cannot authorize an external change: this is a
loopback lab with bounded trust, not secure production custody of a media
mutation channel. Before adding production mutation or recovery, prove the
generation-bound private command channel, fail-closed auth under reassignment,
no old-generation request after replacement, terminal attempt fencing, both
nodes' authoritative observations and exact final compare-and-swap. Do not
use this script's opaque identity directly as present/absent media evidence.
