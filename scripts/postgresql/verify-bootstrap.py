#!/usr/bin/env python3
"""Verify the native PostgreSQL bootstrap on a disposable loopback database.

Requires psycopg 3 and an already running isolated PostgreSQL. Never point
this script at an operational database. Only random test schemas are written.
"""
import base64
import hashlib
import hmac
import os
import sys
from pathlib import Path
from uuid import uuid4

import psycopg
from psycopg.conninfo import conninfo_to_dict
from psycopg.sql import SQL, Identifier

REPO = Path(__file__).resolve().parents[2]
BASELINE = REPO / "sql" / "voglander-postgresql.sql"
MIGRATIONS = [
    "1.0.11-vision-task-events.sql",
    "1.0.12-onvif-devices.sql",
    "1.0.13-onvif-credential-rules.sql",
    "1.0.15-onvif-menu-placement.sql",
]
SCHEMA = "voglander_bootstrap_smoke_" + uuid4().hex


def check(db, query, expected):
    got = db.execute(query).fetchone()
    if got != (expected,):
        raise AssertionError(f"expected {expected!r}, got {got!r}: {query}")


def apply(db, path):
    db.execute(path.read_text(encoding="utf-8"), prepare=False)


def main():
    dsn = os.environ["VOGLANDER_BOOTSTRAP_TEST_DSN"]
    info = conninfo_to_dict(dsn)
    if info.get("host") not in {"127.0.0.1", "::1"} or info.get("hostaddr") not in {None, "127.0.0.1", "::1"}:
        raise ValueError("Only a disposable loopback PostgreSQL is supported")

    with psycopg.connect(dsn, autocommit=True, client_encoding="UTF8") as db:
        db.execute(SQL("CREATE SCHEMA {}").format(Identifier(SCHEMA)))
        try:
            db.execute(SQL("SET search_path TO {}").format(Identifier(SCHEMA)))
            apply(db, BASELINE)
            check(db, "SELECT COUNT(*) FROM tb_dept WHERE dept_code = 'ROOT'", 1)
            row = db.execute("""SELECT u.password FROM tb_user u
                JOIN tb_user_role ur ON ur.user_id = u.id JOIN tb_role r ON r.id = ur.role_id
                WHERE u.username = 'admin' AND r.id = 1""").fetchone()
            if not row or not row[0].startswith("$2a$10$"):
                raise AssertionError("missing built-in admin credential")
            combined = base64.b64decode(row[0][7:], validate=True)
            # Match the existing PasswordUtils algorithm without needing a full JVM startup.
            salt, stored = combined[:16], combined[16:]
            computed = b"admin123"
            for _ in range(10_000):
                computed = hashlib.sha256(salt + computed).digest()
            if not hmac.compare_digest(stored, computed):
                raise AssertionError("default admin password cannot be used by PasswordUtils")
            check(db, """SELECT COUNT(*) FROM tb_role_menu rm JOIN tb_menu m ON rm.menu_id = m.id
                WHERE rm.role_id = 1 AND m.id IN (304, 305, 601, 602, 701, 801)""", 6)
            check(db, """SELECT data_type FROM information_schema.columns
                WHERE table_schema = current_schema() AND table_name = 'tb_biz_task_execution'
                AND column_name = 'retryable'""", "boolean")
            check(db, """SELECT COUNT(*) FROM pg_indexes WHERE schemaname = current_schema()
                AND indexname IN ('idx_status_keepalive','idx_server_ip','idx_device_id','idx_device_status',
                                  'idx_parent_id','idx_dept_name','idx_dept_status')""", 7)
            check(db, """INSERT INTO tb_menu(menu_code, menu_name) VALUES ('SMOKE_NEXT_ID','Synthetic')
                RETURNING id > 80102""", True)
            for name in MIGRATIONS:
                apply(db, REPO / "sql" / "migration" / "postgresql" / name)
            for additional_migration in sys.argv[1:]:
                apply(db, Path(additional_migration))
            check(db, """SELECT COUNT(*) FROM tb_menu
                WHERE menu_code = 'MediaOnvif' AND parent_id = 500""", 1)
            check(db, """SELECT COUNT(*) FROM tb_device""", 0)
            db.execute("""INSERT INTO tb_device(device_id, ip, port, server_ip)
                VALUES ('synthetic-bootstrap-test', '127.0.0.1', 5000, '127.0.0.1')""")
            try:
                apply(db, BASELINE)
            except psycopg.errors.DuplicateTable:
                db.execute("ROLLBACK")
            else:
                raise AssertionError("A fresh-only bootstrap must reject an installed schema")
            check(db, "SELECT COUNT(*) FROM tb_device WHERE device_id = 'synthetic-bootstrap-test'", 1)
            check(db, "SELECT COUNT(*) FROM tb_menu WHERE menu_code = 'SMOKE_NEXT_ID'", 1)
            version = db.execute("SHOW server_version").fetchone()[0]
            print(f"PostgreSQL {version}: bootstrap, seeds, indexes, native boolean, "
                  "post-baseline migrations, menu sequence, and safe reapply rejection passed")
        finally:
            db.execute("ROLLBACK")
            db.execute("RESET search_path")
            db.execute(SQL("DROP SCHEMA {} CASCADE").format(Identifier(SCHEMA)))


if __name__ == "__main__":
    main()
