"""Clear one locked workspace, not the Docker Desktop bind-source inodes."""
import os
import re
import stat
import sys
from contextlib import contextmanager
from pathlib import Path

BIND_DIRS = {"src", "m2repo", "tmp"}
DIR_FLAGS = os.O_RDONLY | os.O_DIRECTORY | os.O_NOFOLLOW


def linux_mounts():
    # ismount() cannot see Linux bind mounts on the same device. Use the kernel
    # mount table as well, matching the decoded mountpoint (including spaces).
    if not sys.platform.startswith("linux"):
        return set()
    with open("/proc/self/mountinfo", "rb") as table:
        return {
            os.fsdecode(re.sub(rb"\\([0-7]{3})", lambda m: bytes([int(m[1], 8)]), line.split()[4]))
            for line in table
        }


@contextmanager
def directory(name, parent=None, optional=False):
    try:
        fd = os.open(name, DIR_FLAGS, dir_fd=parent)
    except FileNotFoundError:
        if not optional:
            raise
        yield None
        return
    try:
        yield fd
    finally:
        os.close(fd)


def validate(st, path, mounts):
    if st.st_uid != os.geteuid():
        raise ValueError(f"unowned entry: {path.name}")
    if str(path) in mounts or (stat.S_ISDIR(st.st_mode) and os.path.ismount(path)):
        raise ValueError(f"mount point in workspace cleanup scope: {path.name}")


def walk(fd, path, mounts, *, top=False, delete=False):
    for name in os.listdir(fd):
        entry = path / name
        st = os.stat(name, dir_fd=fd, follow_symlinks=False)
        validate(st, entry, mounts)
        if top and name == ".run.lock":
            # Legacy owners use this inode. Keep it even when the probe/lock is
            # idle so an old client and a new cleanup never split its lock.
            if not stat.S_ISREG(st.st_mode) or st.st_nlink != 1:
                raise ValueError("legacy run lock is not a private regular file")
        elif stat.S_ISDIR(st.st_mode):
            with directory(name, fd) as child:
                observed = os.fstat(child)
                if (st.st_dev, st.st_ino) != (observed.st_dev, observed.st_ino):
                    raise ValueError("workspace directory changed during cleanup")
                walk(child, entry, mounts, delete=delete)
            if delete and not (top and name in BIND_DIRS):
                os.rmdir(name, dir_fd=fd)
        elif top and name in BIND_DIRS:
            raise ValueError(f"bind source is not a real directory: {name}")
        elif delete:
            os.unlink(name, dir_fd=fd)


def check_legacy(root, name):
    # The legacy owner can still be modifying payload. Check only what we
    # will open for the lock probe; full tree preflight happens under both locks.
    mounts = linux_mounts()
    with directory(root) as parent, directory(name, parent) as work:
        validate(os.fstat(parent), root, mounts)
        path = root / name
        validate(os.fstat(work), path, mounts)
        lock = os.stat(".run.lock", dir_fd=work, follow_symlinks=False)
        validate(lock, path / ".run.lock", mounts)
        if not stat.S_ISREG(lock.st_mode) or lock.st_nlink != 1:
            raise ValueError("legacy run lock is not a private regular file")


def clean(root, log_root, name):
    mounts = linux_mounts()
    log_name = re.compile(re.escape(name) + r"-[0-9]{8}T[0-9]{6}Z\.log")
    with directory(root, optional=True) as parent, directory(log_root, optional=True) as logs:
        # Re-open the leaf beneath an already verified directory fd. A symlink
        # in the workspace tree is unlinked, not traversed.
        matching = []
        if parent is not None:
            validate(os.fstat(parent), root, mounts)
        if logs is not None:
            validate(os.fstat(logs), log_root, mounts)
            matching = [entry for entry in os.listdir(logs) if log_name.fullmatch(entry)]
            for entry in matching:
                st = os.stat(entry, dir_fd=logs, follow_symlinks=False)
                validate(st, log_root / entry, mounts)
                if stat.S_ISDIR(st.st_mode):
                    raise ValueError("workspace log path is a directory")
        if parent is not None:
            with directory(name, parent, optional=True) as work:
                if work is not None:
                    path = root / name
                    validate(os.fstat(work), path, mounts)
                    walk(work, path, mounts, top=True)
                    walk(work, path, mounts, top=True, delete=True)
        for entry in matching:
            os.unlink(entry, dir_fd=logs)


if __name__ == "__main__":
    try:
        root, logs, name = sys.argv[1:4]
        if not name or name.startswith(".") or "/" in name:
            raise ValueError("invalid workspace name")
        if sys.argv[4:] == ["--check-legacy"]:
            check_legacy(Path(root), name)
        elif not sys.argv[4:]:
            clean(Path(root), Path(logs), name)
        else:
            raise ValueError("invalid cleanup arguments")
    except (OSError, ValueError) as e:
        print(f"clean: {e}", file=sys.stderr)
        sys.exit(1)
