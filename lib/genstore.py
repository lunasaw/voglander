"""Generation store for the shared Maven download cache.

A generation is a complete Maven local repository that was resolved from a
trusted upstream with strict checksums, verified file by file, described by a
SHA-256 manifest and sealed read-only. Readers only ever see generations that
were published through the `current` pointer, which is swapped with an atomic
rename. Writers serialise on a kernel advisory lock that carries an owner
token; the kernel releases it when the owning process tree exits, so no stale
lock is ever reclaimed by guessing.
"""

import argparse
import fcntl
import hashlib
import json
import os
import socket
import stat
import sys
import time
import uuid

CHECKSUM_SUFFIXES = {".sha1": "sha1", ".md5": "md5", ".sha256": "sha256", ".sha512": "sha512"}
BOOKKEEPING_NAMES = {"_remote.repositories", "resolver-status.properties"}
FORBIDDEN_SUFFIXES = (".lastUpdated", ".part", ".tmp", ".lock")
MANIFEST = "MANIFEST.tsv"
META = "GENERATION.json"
REPO = "repository"

# lock-exec exit codes, distinct from anything the wrapped command reports
# for itself: busy lock (EX_TEMPFAIL) and the shell conventions for exec errors.
EXIT_LOCK_BUSY = 75
EXIT_CANNOT_EXEC = 126
EXIT_NOT_FOUND = 127


def fail(msg):
    print(f"genstore: error: {msg}", file=sys.stderr)
    sys.exit(1)


def file_digest(path, algo):
    h = hashlib.new(algo)
    with open(path, "rb") as fh:
        for chunk in iter(lambda: fh.read(1 << 20), b""):
            h.update(chunk)
    return h.hexdigest()


def walk_files(root):
    for dirpath, dirnames, filenames in os.walk(root):
        dirnames.sort()
        for name in sorted(filenames):
            full = os.path.join(dirpath, name)
            yield os.path.relpath(full, root), full


# ---------------------------------------------------------------------------
# Verification
# ---------------------------------------------------------------------------

def classify(rel):
    name = os.path.basename(rel)
    parts = rel.split(os.sep)
    if any(p.endswith("-SNAPSHOT") for p in parts) or "-SNAPSHOT" in name:
        return "forbidden", "snapshot artifact"
    if any(p == ".locks" for p in parts):
        return "forbidden", "resolver lock file"
    if name.endswith(FORBIDDEN_SUFFIXES):
        return "forbidden", "incomplete or failed transfer marker"
    for suffix in CHECKSUM_SUFFIXES:
        if name.endswith(suffix):
            return "checksum", suffix
    if name in BOOKKEEPING_NAMES or (name.startswith("maven-metadata-") and name.endswith(".xml")):
        return "bookkeeping", None
    return "artifact", None


def read_sidecar(path):
    with open(path, "r", encoding="ascii", errors="replace") as fh:
        tokens = fh.read().split()
    return tokens[0].lower() if tokens else ""


def verify_tree(repo, manifest_path=None):
    """Return (report, problems). Every artifact must carry a SHA-1 sidecar."""
    problems = []
    counts = {"artifact": 0, "checksum": 0, "bookkeeping": 0, "verified_pairs": 0,
              "unverified": 0}
    files = dict(walk_files(repo))
    for rel, full in files.items():
        st = os.lstat(full)
        if not stat.S_ISREG(st.st_mode):
            problems.append(f"not a regular file: {rel}")
            continue
        kind, detail = classify(rel)
        if kind == "forbidden":
            problems.append(f"{detail}: {rel}")
        elif kind == "checksum":
            counts["checksum"] += 1
            target = rel[: -len(detail)]
            if target not in files:
                problems.append(f"checksum without artifact: {rel}")
        elif kind == "bookkeeping":
            counts["bookkeeping"] += 1
            for suffix, algo in CHECKSUM_SUFFIXES.items():
                if rel + suffix in files:
                    counts["verified_pairs"] += 1
                    if read_sidecar(files[rel + suffix]) != file_digest(full, algo):
                        problems.append(f"{algo} mismatch: {rel}")
        else:
            counts["artifact"] += 1
            if rel + ".sha1" not in files:
                counts["unverified"] += 1
                problems.append(f"artifact without sha1: {rel}")
            for suffix, algo in CHECKSUM_SUFFIXES.items():
                if rel + suffix in files:
                    counts["verified_pairs"] += 1
                    if read_sidecar(files[rel + suffix]) != file_digest(full, algo):
                        problems.append(f"{algo} mismatch: {rel}")
    if manifest_path is not None:
        problems.extend(compare_manifest(repo, files, manifest_path))
    counts["files"] = len(files)
    counts["problems"] = len(problems)
    return counts, problems


def compare_manifest(repo, files, manifest_path):
    problems = []
    expected = load_manifest(manifest_path)
    for rel in sorted(set(expected) - set(files)):
        problems.append(f"missing from tree: {rel}")
    for rel in sorted(set(files) - set(expected)):
        problems.append(f"not in manifest: {rel}")
    for rel in sorted(set(files) & set(expected)):
        size, digest = expected[rel]
        full = files[rel]
        if os.path.getsize(full) != size or file_digest(full, "sha256") != digest:
            problems.append(f"manifest sha256 mismatch: {rel}")
    return problems


def load_manifest(path):
    entries = {}
    with open(path, "r", encoding="utf-8") as fh:
        for line in fh:
            digest, size, rel = line.rstrip("\n").split("\t", 2)
            entries[rel] = (int(size), digest)
    return entries


def write_manifest(repo, out):
    lines = []
    for rel, full in walk_files(repo):
        lines.append(f"{file_digest(full, 'sha256')}\t{os.path.getsize(full)}\t{rel}\n")
    with open(out, "w", encoding="utf-8") as fh:
        fh.writelines(lines)
    return file_digest(out, "sha256"), len(lines)


def print_report(label, counts, problems, limit=40):
    summary = " ".join(f"{k}={counts[k]}" for k in
                       ("files", "artifact", "checksum", "bookkeeping", "verified_pairs",
                        "unverified", "problems"))
    print(f"verify[{label}]: {summary}")
    for p in problems[:limit]:
        print(f"verify[{label}]: PROBLEM {p}")
    if len(problems) > limit:
        print(f"verify[{label}]: ... {len(problems) - limit} more problems")


# ---------------------------------------------------------------------------
# Writer lock
# ---------------------------------------------------------------------------

def lock_exec(lockfile, role, timeout_s, argv):
    if not argv:
        fail("lock-exec: no command given")
    fd = os.open(lockfile, os.O_RDWR | os.O_CREAT, 0o644)
    waited = 0.0
    while True:
        try:
            fcntl.flock(fd, fcntl.LOCK_EX | fcntl.LOCK_NB)
            break
        except BlockingIOError:
            if waited == 0.0:
                print(f"genstore: writer lock busy, owner: {read_owner(lockfile)}", flush=True)
            if waited >= timeout_s:
                print(f"genstore: error: writer lock still busy after {int(waited)}s,"
                      f" owner: {read_owner(lockfile)}", file=sys.stderr)
                sys.exit(EXIT_LOCK_BUSY)
            time.sleep(2)
            waited += 2
    token = uuid.uuid4().hex
    owner = {"token": token, "pid": os.getpid(), "host": socket.gethostname(),
             "role": role, "since": time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime())}
    os.ftruncate(fd, 0)
    os.pwrite(fd, (json.dumps(owner) + "\n").encode(), 0)
    os.fsync(fd)
    os.set_inheritable(fd, True)
    env = dict(os.environ, MVN_SHARED_LOCK_TOKEN=token, MVN_SHARED_LOCK_FD=str(fd))
    # exec keeps the pid and the open file description, so the lock lives
    # exactly as long as the writer process tree.
    try:
        os.execvpe(argv[0], argv, env)
    except OSError as exc:
        # The lock is released when this process exits; the owner record stays
        # as the last-holder trace, like after any other exit.
        print(f"genstore: error: cannot exec {argv[0]!r}: {exc.strerror}", file=sys.stderr)
        sys.exit(EXIT_NOT_FOUND if isinstance(exc, FileNotFoundError) else EXIT_CANNOT_EXEC)


def read_owner(lockfile):
    try:
        with open(lockfile, "r", encoding="utf-8") as fh:
            return fh.read().strip() or "{}"
    except FileNotFoundError:
        return "{}"


def assert_lock_owner(lockfile, token):
    if not token:
        fail("not running under the writer lock")
    try:
        owner = json.loads(read_owner(lockfile))
    except json.JSONDecodeError:
        fail("writer lock owner record unreadable")
    if owner.get("token") != token:
        fail(f"writer lock is owned by someone else: {owner}")
    probe = os.open(lockfile, os.O_RDWR)
    try:
        fcntl.flock(probe, fcntl.LOCK_EX | fcntl.LOCK_NB)
    except BlockingIOError:
        return
    else:
        fcntl.flock(probe, fcntl.LOCK_UN)
        fail("writer lock is not held although the token matches")
    finally:
        os.close(probe)


# ---------------------------------------------------------------------------
# Generations
# ---------------------------------------------------------------------------

def fsync_dir(path):
    fd = os.open(path, os.O_RDONLY)
    try:
        os.fsync(fd)
    finally:
        os.close(fd)


def set_tree_mode(root, file_mode, dir_mode):
    for dirpath, dirnames, filenames in os.walk(root):
        for name in filenames:
            os.chmod(os.path.join(dirpath, name), file_mode)
        os.chmod(dirpath, dir_mode)


def generation_paths(store, gen_id):
    base = os.path.join(store, "generations", gen_id)
    return base, os.path.join(base, REPO), os.path.join(base, MANIFEST), os.path.join(base, META)


def resolve_current(store):
    link = os.path.join(store, "current")
    try:
        target = os.readlink(link)
    except FileNotFoundError:
        fail("no published generation yet (run `mvn-shared warm` first)")
    gen_id = os.path.basename(target)
    base, repo, manifest, meta = generation_paths(store, gen_id)
    with open(meta, "r", encoding="utf-8") as fh:
        info = json.load(fh)
    if info.get("state") != "published" or info.get("id") != gen_id:
        fail(f"generation {gen_id} is not a published generation")
    if file_digest(manifest, "sha256") != info.get("manifest_sha256"):
        fail(f"generation {gen_id} manifest does not match its metadata")
    return gen_id, base, repo, manifest, info


def cmd_publish(args):
    lockfile = os.path.join(args.store, ".writer.lock")
    token = os.environ.get("MVN_SHARED_LOCK_TOKEN", "")
    assert_lock_owner(lockfile, token)
    stage = os.path.join(args.store, "staging", args.id)
    repo = os.path.join(stage, REPO)
    if not os.path.isdir(repo):
        fail(f"staging repository missing: {repo}")

    counts, problems = verify_tree(repo)
    print_report("staging", counts, problems)
    if problems:
        fail(f"staging {args.id} failed verification; current pointer unchanged")

    manifest = os.path.join(stage, MANIFEST)
    manifest_sha, entries = write_manifest(repo, manifest)
    set_tree_mode(repo, 0o444, 0o555)
    counts, problems = verify_tree(repo, manifest)
    print_report("sealed", counts, problems)
    if problems:
        fail(f"staging {args.id} changed while sealing; current pointer unchanged")

    with open(args.provenance, "r", encoding="utf-8") as fh:
        provenance = json.load(fh)
    info = dict(provenance, id=args.id, state="published", manifest_sha256=manifest_sha,
                files=entries, verified_pairs=counts["verified_pairs"],
                published_at=time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime()),
                writer_token=token)
    meta = os.path.join(stage, META)
    with open(meta, "w", encoding="utf-8") as fh:
        json.dump(info, fh, indent=2, sort_keys=True)
        fh.write("\n")
    os.chmod(manifest, 0o444)
    os.chmod(meta, 0o444)

    assert_lock_owner(lockfile, token)
    gens = os.path.join(args.store, "generations")
    os.makedirs(gens, exist_ok=True)
    final = os.path.join(gens, args.id)
    os.rename(stage, final)
    os.chmod(final, 0o555)
    fsync_dir(gens)

    current = os.path.join(args.store, "current")
    previous_target = os.readlink(current) if os.path.islink(current) else None
    swap_link(args.store, "current", os.path.join("generations", args.id), token)
    if previous_target:
        swap_link(args.store, "previous", previous_target, token)
    print(f"published generation {args.id} manifest_sha256={manifest_sha} files={entries}"
          f" previous={os.path.basename(previous_target) if previous_target else 'none'}")


def swap_link(store, name, target, token):
    tmp = os.path.join(store, f".{name}.{token}")
    os.symlink(target, tmp)
    os.replace(tmp, os.path.join(store, name))
    fsync_dir(store)


def cmd_current(args):
    gen_id, base, repo, manifest, info = resolve_current(args.store)
    print(f"{gen_id}\t{base}")


def cmd_verify_copy(args):
    gen_id, base, repo, manifest, info = resolve_generation(args.store, args.id)
    files = dict(walk_files(args.copy))
    problems = compare_manifest(args.copy, files, manifest)
    if problems:
        for p in problems[:40]:
            print(f"verify[copy]: PROBLEM {p}")
        fail(f"private copy of {gen_id} does not match the manifest ({len(problems)} problems)")
    print(f"verify[copy]: generation={gen_id} files={len(files)} problems=0")


def resolve_generation(store, gen_id):
    base, repo, manifest, meta = generation_paths(store, gen_id)
    with open(meta, "r", encoding="utf-8") as fh:
        info = json.load(fh)
    if info.get("state") != "published" or file_digest(manifest, "sha256") != info.get("manifest_sha256"):
        fail(f"generation {gen_id} is not an intact published generation")
    return gen_id, base, repo, manifest, info


def cmd_verify(args):
    counts, problems = verify_tree(args.repo, args.manifest)
    print_report(args.label, counts, problems, limit=args.limit)
    sys.exit(1 if problems else 0)


def cmd_rollback(args):
    lockfile = os.path.join(args.store, ".writer.lock")
    token = os.environ.get("MVN_SHARED_LOCK_TOKEN", "")
    assert_lock_owner(lockfile, token)
    prev = os.path.join(args.store, "previous")
    if not os.path.islink(prev):
        fail("no previous generation to roll back to")
    prev_target = os.readlink(prev)
    resolve_generation(args.store, os.path.basename(prev_target))
    cur_target = os.readlink(os.path.join(args.store, "current"))
    swap_link(args.store, "current", prev_target, token)
    swap_link(args.store, "previous", cur_target, token)
    print(f"current={os.path.basename(prev_target)} previous={os.path.basename(cur_target)}")


def lock_path(args):
    return args.lock or os.path.join(args.store, ".writer.lock")


def cmd_lock_exec(args):
    lock_exec(lock_path(args), args.role, args.timeout, args.argv)


def cmd_assert_owner(args):
    assert_lock_owner(lock_path(args), os.environ.get("MVN_SHARED_LOCK_TOKEN", ""))


def cmd_lock_state(args):
    """Exit 0 when the run that owned `token` is gone, 3 when it may still be alive.

    A token is written only after its run acquired the lock, so a free lock or
    a lock recorded under another token means that run's process tree exited.
    A holder that has not written its record yet still shows the old token and
    is treated as alive, which errs on the side of not removing anything.
    """
    lockfile = lock_path(args)
    if not os.path.isabs(lockfile) or not os.path.exists(lockfile):
        # Cannot prove the owner exited, so the container is kept.
        print(f"unknown (lock file not found: {lockfile})")
        sys.exit(3)
    probe = os.open(lockfile, os.O_RDWR)
    try:
        fcntl.flock(probe, fcntl.LOCK_EX | fcntl.LOCK_NB)
    except BlockingIOError:
        try:
            holder = json.loads(read_owner(lockfile)).get("token")
        except json.JSONDecodeError:
            holder = None
        if holder == args.token or holder is None:
            print(f"alive (lock held, owner token {holder})")
            sys.exit(3)
        print(f"gone (lock now held by token {holder})")
        return
    else:
        fcntl.flock(probe, fcntl.LOCK_UN)
        print("gone (lock free)")
    finally:
        os.close(probe)


def cmd_owner(args):
    print(read_owner(os.path.join(args.store, ".writer.lock")))


def main():
    p = argparse.ArgumentParser(prog="genstore")
    sub = p.add_subparsers(dest="cmd", required=True)

    s = sub.add_parser("publish"); s.add_argument("--store", required=True)
    s.add_argument("--id", required=True); s.add_argument("--provenance", required=True)
    s.set_defaults(fn=cmd_publish)

    s = sub.add_parser("current"); s.add_argument("--store", required=True)
    s.set_defaults(fn=cmd_current)

    s = sub.add_parser("verify-copy"); s.add_argument("--store", required=True)
    s.add_argument("--id", required=True); s.add_argument("--copy", required=True)
    s.set_defaults(fn=cmd_verify_copy)

    s = sub.add_parser("verify"); s.add_argument("--repo", required=True)
    s.add_argument("--manifest"); s.add_argument("--label", default="tree")
    s.add_argument("--limit", type=int, default=40)
    s.set_defaults(fn=cmd_verify)

    s = sub.add_parser("rollback"); s.add_argument("--store", required=True)
    s.set_defaults(fn=cmd_rollback)

    s = sub.add_parser("lock-exec"); s.add_argument("--store")
    s.add_argument("--lock", help="lock file (default: <store>/.writer.lock)")
    s.add_argument("--role", default="warm"); s.add_argument("--timeout", type=int, default=1800)
    s.add_argument("argv", nargs=argparse.REMAINDER)
    s.set_defaults(fn=cmd_lock_exec)

    s = sub.add_parser("assert-owner"); s.add_argument("--store")
    s.add_argument("--lock", help="lock file (default: <store>/.writer.lock)")
    s.set_defaults(fn=cmd_assert_owner)

    s = sub.add_parser("lock-state"); s.add_argument("--store")
    s.add_argument("--lock", help="lock file (default: <store>/.writer.lock)")
    s.add_argument("--token", required=True)
    s.set_defaults(fn=cmd_lock_state)

    s = sub.add_parser("owner"); s.add_argument("--store", required=True)
    s.set_defaults(fn=cmd_owner)

    args = p.parse_args()
    if hasattr(args, "lock") and not (args.lock or args.store):
        p.error(f"{args.cmd}: --store or --lock is required")
    if getattr(args, "argv", None) and args.argv[0] == "--":
        args.argv = args.argv[1:]
    args.fn(args)


if __name__ == "__main__":
    main()
