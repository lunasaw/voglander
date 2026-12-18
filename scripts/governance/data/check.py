"""DB-01 / LOCK-01. Run from the checkout root with Python 3 and JDK 17."""
import argparse
from collections import Counter
from hashlib import sha256
from io import BytesIO
from pathlib import Path
import re
import subprocess
import sys
import tempfile
import unittest
from xml.etree import ElementTree
from zipfile import ZipFile

ROOT = Path(__file__).resolve().parents[3]
sys.path.insert(0, str(ROOT / "scripts/backend-regression"))
import focused

SQLITE = "io.github.lunasaw.voglander.repository.config.SqliteProtectionTest"
LOCKS = "io.github.lunasaw.voglander.repository.config.LockProtectionTest"
DB_METHODS = ("freshAndRestart", "legacyUpgradeAfterRollback", "unrelatedTableCannotProveCompleteness")
LOCK_METHODS = ("roleWaiterOwnership", "tokenProtectsSuccessorAfterExpiry",
                "userRoleCommitAndRollback", "completionCallbackKeepsOwnership")
REQUIRED = {"sql/voglander-sqlite.sql", "sql/voglander.sql", "sql/voglander-postgresql.sql"}
TOKENS = re.compile(r"""--[^\n]*|/\*.*?\*/|'(?:''|[^'])*'|"(?:""|[^"])*"|`[^`]*`|\[[^\]]*\]|\w+|[^\s]""", re.S)


def sql_tokens(sql):
    for token in TOKENS.findall(sql):
        # MySQL and MariaDB executable comments may contain individual keywords or entire statements.
        executable = re.match(r"/\*(?:M)?!\d*", token, re.I)
        if executable:
            yield from sql_tokens(token[executable.end():-2])
        elif not token.startswith(("--", "/*")):
            yield token if token[0] in "'\"`[" else token.casefold()


def destructive(sql):
    """Recognize explicit DDL tokens only. Do not run SQL supplied by a PR."""
    tokens = list(sql_tokens(sql))
    hits = Counter()
    for index, token in enumerate(tokens):
        if token not in ("drop", "truncate"):
            continue
        end = tokens.index(";", index) if ";" in tokens[index:] else len(tokens)
        hits[tuple(tokens[index:end])] += 1
    return hits


def audit(old, new):
    if not REQUIRED <= new.keys() or not old:
        raise ValueError("empty SQL inventory or missing dialect script")
    for dialect in ("sqlite", "mysql", "postgresql"):
        if not any(path.startswith("sql/migration/" + dialect + "/") for path in new):
            raise ValueError("missing migrations for " + dialect)
    for path in sorted(old.keys() - new.keys()):
        raise ValueError("missing historical script " + path)
    for path, content in new.items():
        if not content.strip():
            raise ValueError("empty SQL script " + path)
        original = old.get(path, b"")
        if original != content:
            print("[DB-01] review", path, sha256(content).hexdigest())
            extra = destructive(content.decode("utf8")) - destructive(original.decode("utf8"))
            if extra:
                raise ValueError(f"{path}: new destructive DDL {next(iter(extra))[0]} "
                                 "requires a separate migration and preservation review")


def compare(expected, actual):
    if not expected or expected.keys() != actual.keys():
        raise ValueError("SQL resource inventory mismatch " + str(sorted(expected.keys() ^ actual.keys())))
    for path in expected:
        if actual[path] != expected[path]:
            raise ValueError("SQL resource bytes differ at " + path)
    print("[DB-01] matching SQLite resources:", len(expected))


def packaged(files, jar=None):
    expected = {"db/" + p[4:]: value for p, value in files.items()
                if p == "sql/voglander-sqlite.sql" or p.startswith("sql/migration/sqlite/")}
    if jar:
        with ZipFile(jar) as archive:
            paths = [p for p in archive.namelist() if p.startswith("db/") and p.endswith(".sql")]
            if len(paths) != len(set(paths)):
                raise ValueError("duplicate SQL resource in jar")
            compare(expected, {p: archive.read(p) for p in paths})
    else:
        target = Path("voglander-repository/target/classes")
        compare(expected, {p.relative_to(target).as_posix(): p.read_bytes()
                           for p in (target / "db").rglob("*.sql")})


def files():
    return {p.as_posix(): p.read_bytes() for p in sorted(Path("sql").rglob("*"))
            if p.suffix.lower() == ".sql" and p.is_file()}


def tag_scope(web):
    root = ElementTree.parse(web / "pom.xml")
    values = [node.text for node in root.findall(".//{*}governance.excludedGroups")]
    exclusions = [node.text for node in root.findall(".//{*}excludedGroups")]
    if values != ["governance-redis"] or exclusions != ["${governance.excludedGroups}"]:
        raise ValueError("[TEST-01] unexpected Surefire tag exclusions")
    source = web / "src/test/java"
    tagged = {path for path in source.rglob("*.java") if '"governance-redis"' in path.read_text()}
    if tagged != {source / (LOCKS.replace(".", "/") + ".java")}:
        raise ValueError("[TEST-01] governance-redis reserved for LockProtectionTest")


def scan(base):
    tag_scope(Path("voglander-web"))
    def git(*args):
        return subprocess.check_output(["git", *args])
    commit = git("rev-parse", "--verify", "--end-of-options", base + "^{commit}").decode().strip()
    entries = {}
    for item in git("ls-tree", "-r", "-z", commit, "--", "sql").split(b"\0"):
        if item.lower().endswith(b".sql"):
            metadata, path = item.split(b"\t", 1)
            entries[path.decode()] = metadata.split()[-1]
    request = b"".join(oid + b"\n" for oid in entries.values())
    stream = BytesIO(subprocess.check_output(["git", "cat-file", "--batch"], input=request))
    old = {}
    for path, oid in entries.items():
        header = stream.readline().split()
        if header[:2] != [oid, b"blob"]:
            raise ValueError("missing source " + path)
        old[path] = stream.read(int(header[2]))
        if stream.read(1) != b"\n":
            raise ValueError("truncated source " + path)
    current = files()
    audit(old, current)
    print(f"[DB-01] {len(current)} SQL scripts compared against {commit}")


def run(mode):
    if mode.startswith("locks"):
        probe, methods = LOCKS, LOCK_METHODS
    else:
        probe = SQLITE
        methods = (*DB_METHODS, "diagnoseMissingSentinel")
    report = focused.REPORTS / ("TEST-" + probe + ".xml")
    if report.is_symlink() or report.parent.is_symlink():
        raise ValueError("refusing symlinked Surefire output")
    report.unlink(missing_ok=True)
    command = ["mvn", "-B", "-ntp", "-pl", "voglander-web", "-am", "-Djacoco.skip=true",
               "-Dsurefire.failIfNoSpecifiedTests=false", "-Dtest=" + probe + "#" + "+".join(methods),
               "-Dgovernance.sqlite.release=" + str(mode == "release").lower(),
               "-Dgovernance.excludedGroups=governance-none",
               "-Dgovernance.locks.strict=" + str(mode == "locks-strict").lower(), "test"]
    result = subprocess.run(command)
    if report.is_file():
        for case in ElementTree.parse(report).iter("testcase"):
            for line in (case.findtext("system-out") or "").splitlines():
                if line.startswith(("[DB-01", "[LOCK-01")):
                    print(line)
    if result.returncode:
        raise SystemExit(result.returncode)
    if mode == "release" and "[DB-01] release mode active" not in report.read_text():
        raise ValueError("strict release mode not executed")
    with tempfile.TemporaryDirectory() as directory:
        focused.REPORTS = Path(directory)
        (focused.REPORTS / report.name).write_bytes(report.read_bytes())
        focused.verify([probe + "#" + method for method in methods])
    if probe == SQLITE:
        packaged(files())


class DataTests(unittest.TestCase):
    def test_reserved_tag(self):
        with tempfile.TemporaryDirectory() as temp:
            web = Path(temp)
            (web / "pom.xml").write_bytes(Path("voglander-web/pom.xml").read_bytes())
            probe = web / "src/test/java" / (LOCKS.replace(".", "/") + ".java")
            probe.parent.mkdir(parents=True)
            probe.write_text('@Tag("governance-redis")')
            tag_scope(web)
            probe.with_name("OtherTest.java").write_bytes(probe.read_bytes())
            with self.assertRaisesRegex(ValueError, "TEST-01"):
                tag_scope(web)

    def test_ddl(self):
        original = {name: b"SELECT 1;" for name in REQUIRED}
        for dialect in ("mysql", "postgresql", "sqlite"):
            original["sql/migration/" + dialect + "/a.sql"] = b"DROP TABLE old;"
        name = "sql/migration/sqlite/a.sql"
        audit(original, {**original, name: b"/* drop table x */drop\nTABLE old;SELECT 'DROP TABLE x';"})
        for extra in (b"DROP TABLE old;", b"TRUNCATE TABLE old;", b"ALTER TABLE old DROP COLUMN name;"):
            with self.assertRaisesRegex(ValueError, "destructive"):
                audit(original, {**original, name: original[name] + extra})
        with self.assertRaises(ValueError):
            audit(original, {})

    def test_packaging(self):
        compare({"db/a.sql": b"a"}, {"db/a.sql": b"a"})
        for actual in ({}, {"db/a.sql": b"b"}, {"db/a.sql": b"a", "db/b.sql": b"b"}):
            with self.assertRaises(ValueError):
                compare({"db/a.sql": b"a"}, actual)

    def test_quoted_targets_and_mysql(self):
        self.assertNotEqual(destructive("DROP TABLE 'a'"), destructive("DROP TABLE 'b'"))
        self.assertFalse(destructive("/* DROP TABLE old */ SELECT 'DROP TABLE old';"))
        for sql in ("/*!80000 DROP TABLE old */;", "/*M! DROP */ TABLE old;"):
            self.assertEqual(destructive("DROP TABLE old;"), destructive(sql))


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("mode", choices=("scan", "sqlite", "release", "locks", "locks-strict", "selftest"))
    parser.add_argument("--base", default="HEAD")
    parser.add_argument("--packaged", action="store_true")
    parser.add_argument("--jar", type=Path)
    args = parser.parse_args()
    if ROOT != Path.cwd():
        parser.error("run from the checkout root")
    try:
        if args.mode == "scan":
            scan(args.base)
            if args.packaged or args.jar:
                packaged(files(), args.jar)
        elif args.mode == "selftest":
            unittest.main(argv=[sys.argv[0]], verbosity=2)
        else:
            run(args.mode)
    except (OSError, ValueError, subprocess.CalledProcessError) as error:
        raise SystemExit("[DB-01 / LOCK-01] " + str(error) + " — see docs/development/data-rules.md")
