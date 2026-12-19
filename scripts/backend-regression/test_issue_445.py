"""Exercise the release SQL on disposable SQLite copies, including same-connection retries."""
import sqlite3
import unittest
from pathlib import Path


SQL = Path(__file__).resolve().parents[2] / "sql"
TASK = "1.0.9-durable-business-task-engine.sql"
MENU = "1.0.10-menu-restructure.sql"
TASK_IDS = (800, 801, 80101, 80102)
CASCADE_IDS = (601, 602, 60101, 60102, 60103, 60104, 60201, 60202, 60203)


def script(name):
    return (SQL / "migration/sqlite" / name).read_text(encoding="utf-8")


def upgrade(db, name):
    db.executescript("BEGIN;\n" + script(name) + "\nCOMMIT;")


def state(db):
    tables = ["tb_menu", "tb_role_menu", "tb_role", "sqlite_master"]
    if db.execute("SELECT 1 FROM sqlite_master WHERE name='tb_export_task'").fetchone():
        tables.append("tb_export_task")
    return {name: db.execute(f"SELECT * FROM {name} ORDER BY 1").fetchall() for name in tables}


def grants(db):
    return db.execute("SELECT r.role_id, m.id, m.menu_code, m.permission, m.status FROM tb_role_menu r "
                      "LEFT JOIN tb_menu m ON m.id=r.menu_id ORDER BY r.role_id, m.id").fetchall()


def remove_group(db, ids):
    db.execute(f"DELETE FROM tb_role_menu WHERE menu_id IN {ids}")
    db.execute(f"DELETE FROM tb_menu WHERE id IN {ids}")


def use_old_task_ids(db):
    for old, new in zip((600, 601, 60101, 60102), TASK_IDS):
        db.execute("UPDATE tb_role_menu SET menu_id=? WHERE menu_id=?", (old, new))
        db.execute("UPDATE tb_menu SET id=? WHERE id=?", (old, new))
        db.execute("UPDATE tb_menu SET parent_id=? WHERE parent_id=?", (old, new))


def use_old_cascade_root(db):
    db.executescript("""
        INSERT INTO tb_menu(id,parent_id,menu_code,menu_name,menu_type,path,component,permission)
            VALUES(600,0,'Cascade','cascade.title',1,'/cascade','','');
        UPDATE tb_menu SET parent_id=600,path=substr(path,8),sort_order=sort_order-2 WHERE id IN (601,602);
    """)


def custom_menu(db, path):
    db.execute("INSERT INTO tb_menu(id,parent_id,menu_code,menu_name,menu_type,path,component,permission) "
               "VALUES(981,2,'CustomReports','custom.reports',2,?,'/custom/reports','Task:Query')", (path,))
    db.executescript("INSERT INTO tb_role_menu(role_id,menu_id) VALUES (1,981),(2,2),(2,981);")


class MenuUpgradeTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.seed = sqlite3.connect(":memory:")
        cls.addClassCleanup(cls.seed.close)
        cls.seed.executescript((SQL / "voglander-sqlite.sql").read_text(encoding="utf-8"))

    def database(self):
        db = sqlite3.connect(":memory:")
        self.addCleanup(db.close)
        self.seed.backup(db)
        return db

    def unchanged(self, db, *steps):
        before = state(db)
        for step in steps:
            upgrade(db, step)
            self.assertEqual(before, state(db), step)

    def test_current_grants_and_revocations_survive_repeated_upgrades(self):
        db = self.database()
        db.executescript("""
            DELETE FROM tb_role_menu WHERE role_id=1 AND menu_id IN (60101,80102);
            INSERT INTO tb_role (id,role_name,status) VALUES (21,'disabled',0),(22,'both',1),(23,'none',1);
            INSERT INTO tb_role_menu(role_id,menu_id) VALUES (2,601),(21,60101),(22,60103),(22,80101);
            UPDATE tb_menu SET status=0,menu_name='custom',sort_order=93,extend='kept' WHERE id IN (602,80101);
        """)
        self.unchanged(db, TASK, MENU, TASK, MENU)

    def test_previous_task_grants_move_by_code_once(self):
        for steps in [(TASK, MENU), (MENU,)]:
            with self.subTest(steps=steps):
                db = self.database()
                remove_group(db, CASCADE_IDS)
                db.executescript("""
                    DELETE FROM tb_role_menu WHERE role_id=1 AND menu_id=80102;
                    INSERT INTO tb_role_menu(role_id,menu_id) VALUES (2,801),(21,80101),(22,80102);
                    UPDATE tb_menu SET menu_name='kept',sort_order=82,extend='kept',status=0 WHERE id=80102;
                """)
                expected = state(db)
                use_old_task_ids(db)
                for step in steps:
                    upgrade(db, step)
                actual = state(db)
                self.assertEqual(expected["tb_menu"], [row for row in actual["tb_menu"] if row[0] not in CASCADE_IDS])
                self.assertEqual(expected["tb_role_menu"],
                                 [row for row in actual["tb_role_menu"] if row[3] not in CASCADE_IDS])
                self.assertEqual([(1, i) for i in CASCADE_IDS],
                                 [row[:2] for row in grants(db) if row[1] in CASCADE_IDS])
                self.unchanged(db, *steps)

    def test_cascade_moves_without_replacing_pages_or_buttons(self):
        db = self.database()
        remove_group(db, TASK_IDS)
        use_old_cascade_root(db)
        db.executescript("""
            UPDATE tb_menu SET sort_order=77,extend='custom',status=0 WHERE id=602;
            DELETE FROM tb_role_menu WHERE role_id=1 AND menu_id=60104;
            INSERT INTO tb_role_menu(role_id,menu_id) VALUES (1,600),(2,600),(2,601),(21,60101),(22,602);
        """)
        old = grants(db)
        upgrade(db, TASK)
        self.assertEqual(old, [row for row in grants(db) if row[1] not in TASK_IDS])
        self.assertEqual([row for row in grants(self.seed) if row[1] in TASK_IDS],
                         [row for row in grants(db) if row[1] in TASK_IDS])
        upgrade(db, MENU)
        expected = [row for row in old if row[1] != 600] + [(2, 500, "Device", "", 1)]
        self.assertEqual(sorted(expected), [row for row in grants(db) if row[1] not in TASK_IDS])
        self.assertEqual([(601, 500, "/device/cascade/platform", 3, None),
                          (602, 500, "/device/cascade/channel", 77, "custom")],
                         db.execute("SELECT id,parent_id,path,sort_order,extend FROM tb_menu "
                                    "WHERE id IN (601,602) ORDER BY id").fetchall())
        self.assertFalse(db.execute("SELECT 1 FROM tb_menu WHERE id=600 OR parent_id=600").fetchall())
        self.unchanged(db, TASK, MENU)

    def reject(self, db, name):
        before = state(db)
        try:
            with self.assertRaisesRegex(sqlite3.IntegrityError, r"vog_menu_guard\.conflict_key"):
                upgrade(db, name)
            self.assertEqual(before, state(db), "must fail before touching persistent data")
        finally:
            db.rollback()
        self.assertEqual(before, state(db))

    def test_occupied_destination_paths_stop_before_export_or_menu_changes(self):
        paths = ("/task", "/task/center", "/device/cascade/platform", "/device/cascade/channel")
        for path in paths:
            for layout in ("missing", "old_task", "old_cascade", "current"):
                for step in (TASK, MENU):
                    with self.subTest(path=path, layout=layout, step=step):
                        db = self.database()
                        if layout == "missing":
                            remove_group(db, TASK_IDS + CASCADE_IDS)
                        elif layout == "old_task":
                            remove_group(db, CASCADE_IDS)
                            use_old_task_ids(db)
                        elif layout == "old_cascade":
                            use_old_cascade_root(db)
                        custom_menu(db, path)
                        db.execute("CREATE TABLE tb_export_task(id INTEGER PRIMARY KEY)")
                        self.reject(db, step)

    def test_unoccupied_paths_follow_sqlite_equality_and_ignore_shared_permission(self):
        for path in ("/Task/Center", "/task/center ", "/Device/Cascade/Platform",
                     "/device/cascade/platform ", "/cascade/platform", "/custom/reports", None, ""):
            with self.subTest(path=path):
                db = self.database()
                remove_group(db, TASK_IDS + CASCADE_IDS)
                custom_menu(db, path)
                expected = db.execute("SELECT * FROM tb_menu WHERE id=981").fetchone()
                upgrade(db, TASK)
                upgrade(db, MENU)
                self.assertEqual(expected, db.execute("SELECT * FROM tb_menu WHERE id=981").fetchone())
                self.assertEqual([(1,), (2,)], db.execute(
                    "SELECT role_id FROM tb_role_menu WHERE menu_id=981 ORDER BY role_id").fetchall())
                self.assertEqual([(801,), (981,), (80101,)], db.execute(
                    "SELECT id FROM tb_menu WHERE permission='Task:Query' ORDER BY id").fetchall())
                self.unchanged(db, TASK, MENU)

    def test_conflicting_ownership_stops_before_any_write(self):
        for change in (
            "UPDATE tb_menu SET menu_code='Other' WHERE id=80102",
            "UPDATE tb_menu SET menu_code='taskQuery' WHERE id=80101",
            "UPDATE tb_menu SET id=990 WHERE id=601",
            "UPDATE tb_menu SET permission='Task:Query' WHERE id=60101",
            "UPDATE tb_menu SET permission=NULL WHERE id=801",
            "UPDATE tb_menu SET menu_type=2 WHERE id=80101",
            "UPDATE tb_menu SET status=9 WHERE id=80101",
            "UPDATE tb_menu SET path='/custom' WHERE id=601",
            "UPDATE tb_menu SET component=NULL WHERE id=602",
            "UPDATE tb_menu SET parent_id=600 WHERE id=601",
            "UPDATE tb_menu SET permission='Other' WHERE id=500",
            "UPDATE tb_menu SET parent_id=601 WHERE id=502",
            "INSERT INTO tb_role_menu(role_id,menu_id) VALUES (2,600)",
            "DELETE FROM tb_role_menu WHERE menu_id=80102; DELETE FROM tb_menu WHERE id=80102",
            "DELETE FROM tb_role_menu WHERE menu_id=60104; DELETE FROM tb_menu WHERE id=60104",
        ):
            for step in (TASK, MENU):
                with self.subTest(change=change, step=step):
                    db = self.database()
                    db.executescript(change)
                    self.reject(db, step)

    def test_declarations_match_full_schema_across_dialects(self):
        # Execute only the portable, connection-private definitions. Engine-specific DML needs native tests.
        columns = "id,parent_id,menu_code,menu_type,path,component,permission"
        ids = (500,) + TASK_IDS + CASCADE_IDS
        expected = self.seed.execute(f"SELECT {columns} FROM tb_menu WHERE id IN {ids} ORDER BY id").fetchall()
        for dialect in ("mysql", "postgresql", "sqlite"):
            for step in (TASK, MENU):
                with self.subTest(dialect=dialect, step=step):
                    db = sqlite3.connect(":memory:")
                    self.addCleanup(db.close)
                    source = (SQL / "migration" / dialect / step).read_text(encoding="utf-8")
                    declarations, marker, _ = source.partition("UPDATE vog_menu_plan")
                    self.assertTrue(marker)
                    db.executescript(declarations)
                    declared = db.execute(f"SELECT {columns} FROM temp.vog_menu_plan WHERE id<>600 ORDER BY id")
                    self.assertEqual(expected, declared.fetchall())
                    self.assertEqual([(600, 0, "Cascade", 1, "/cascade", "", "")],
                                     db.execute(f"SELECT {columns} FROM temp.vog_menu_plan WHERE id=600").fetchall())

    def test_mixed_task_and_cascade_layout_requires_manual_recovery(self):
        db = self.database()
        remove_group(db, (601, 60101, 60102))
        for old, new in zip((600, 601, 60101, 60102), TASK_IDS):
            db.execute("UPDATE tb_role_menu SET menu_id=? WHERE menu_id=?", (old, new))
            db.execute("UPDATE tb_menu SET id=? WHERE id=?", (old, new))
            db.execute("UPDATE tb_menu SET parent_id=? WHERE parent_id=?", (old, new))
        db.execute("UPDATE tb_menu SET parent_id=600,path='/cascade/channel' WHERE id=602")
        self.reject(db, TASK)
        self.reject(db, MENU)

    def test_disabled_checks_cannot_turn_conflicts_into_writes(self):
        db = self.database()
        db.executescript("PRAGMA ignore_check_constraints=ON; UPDATE tb_menu SET permission=NULL WHERE id=801;")
        self.reject(db, TASK)
        self.reject(db, MENU)

    def test_nonempty_export_is_never_dropped_by_direct_upgrade(self):
        db = self.database()
        remove_group(db, TASK_IDS)
        db.executescript("PRAGMA ignore_check_constraints=ON; CREATE TABLE tb_export_task(id INTEGER PRIMARY KEY);"
                         "INSERT INTO tb_export_task VALUES(8);")
        self.reject(db, TASK)
        db.execute("DELETE FROM tb_export_task")
        upgrade(db, TASK)
        self.assertNotIn("tb_export_task", state(db))
        self.assertEqual(grants(self.seed), grants(db))
        self.unchanged(db, TASK, MENU)


if __name__ == "__main__":
    unittest.main()
