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


def apply_statements(db, source, outer=False):
    """Model a caller that keeps reading after SQL errors, without a CLI or a disk database."""
    if outer:
        source = "BEGIN IMMEDIATE;\n" + source + "\nCOMMIT;\n"
    errors = []
    statement = ""
    for line in source.splitlines(keepends=True):
        statement += line
        if sqlite3.complete_statement(statement):
            try:
                db.execute(statement)
            except sqlite3.DatabaseError as error:
                errors.append(str(error))
            statement = ""
    if statement.strip():
        raise AssertionError("incomplete SQL statement")
    return errors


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
                        self.reject(db, step)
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
                    declarations, marker, _ = source.partition("UPDATE temp.vog_menu_plan" if dialect == "sqlite" else "UPDATE vog_menu_plan")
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

    def test_new_seed_names_cannot_overwrite_custom_pages_or_buttons(self):
        for ids in (TASK_IDS, CASCADE_IDS):
            for item in ids:
                name, = self.seed.execute("SELECT menu_name FROM tb_menu WHERE id=?", (item,)).fetchone()
                for step in (TASK, MENU):
                    with self.subTest(item=item, step=step):
                        db = self.database()
                        remove_group(db, ids)
                        custom_menu(db, "/custom/reports")
                        db.execute("UPDATE tb_menu SET menu_name=? WHERE id=981", (name,))
                        if step == TASK and ids == CASCADE_IDS:
                            self.unchanged(db, TASK)
                        else:
                            self.reject(db, step)

    def test_existing_aliases_and_distinct_names_are_not_new_seed_collisions(self):
        for name in ("task.center.title.custom", "Task.Center.Title", "task.center.title ", "custom.reports"):
            with self.subTest(name=name):
                db = self.database()
                remove_group(db, TASK_IDS)
                custom_menu(db, "/custom/reports")
                db.execute("UPDATE tb_menu SET menu_name=? WHERE id=981", (name,))
                upgrade(db, TASK)
                db.execute("UPDATE tb_menu SET menu_name=? WHERE id=801", (name,))
                self.unchanged(db, TASK, MENU)

    def test_continuing_after_errors_never_commits_partial_upgrades(self):
        for step in (TASK, MENU):
            for problem in ("name", "path", "owner", "grant", "old_grant", "old_menu", "nonempty"):
                if step == MENU and problem == "nonempty":
                    continue  # 1.0.10 does not remove the old export table.
                for outer in (False, True):
                    with self.subTest(problem=problem, step=step, outer=outer):
                        db = self.database()
                        db.isolation_level = None
                        db.executescript("""
                            PRAGMA ignore_check_constraints=ON;
                            CREATE TABLE schema_migration_history(migration_key TEXT PRIMARY KEY);
                            INSERT INTO schema_migration_history VALUES('previous');
                        """)
                        custom_menu(db, "/custom/reports")
                        if problem.startswith("old_"):
                            remove_group(db, CASCADE_IDS)
                            use_old_task_ids(db)
                        else:
                            remove_group(db, TASK_IDS)
                        if problem == "nonempty":
                            db.executescript("""
                                CREATE TABLE tb_export_task(id INTEGER PRIMARY KEY, detail TEXT);
                                CREATE INDEX kept_index ON tb_export_task(detail);
                                INSERT INTO tb_export_task VALUES(7,'must survive');
                            """)
                        elif problem == "path":
                            db.execute("UPDATE tb_menu SET path='/task/center' WHERE id=981")
                        elif problem == "name":
                            db.execute("UPDATE tb_menu SET menu_name='task.center.title' WHERE id=981")
                        elif problem == "owner":
                            db.execute("UPDATE tb_menu SET menu_code='unknown' WHERE id=601")
                        else:
                            event = {"grant": "INSERT ON tb_role_menu WHEN new.menu_id=801",
                                     "old_grant": "UPDATE ON tb_role_menu WHEN new.menu_id=801",
                                     "old_menu": "UPDATE ON tb_menu WHEN new.id=801"}[problem]
                            db.execute(f"CREATE TRIGGER stop_write BEFORE {event} "
                                       "BEGIN SELECT RAISE(ABORT,'write failed'); END")
                        before = list(db.iterdump())
                        errors = apply_statements(db, script(step), outer=outer)
                        expected = "write failed" if problem in ("grant", "old_grant", "old_menu") else "vog_menu_guard"
                        self.assertTrue(errors, "the conflict must raise an error")
                        self.assertIn(expected, errors[0])
                        self.assertFalse(db.in_transaction)
                        self.assertEqual(before, list(db.iterdump()))
                        restored = sqlite3.connect(":memory:")
                        self.addCleanup(restored.close)
                        db.backup(restored)
                        self.assertEqual([("ok",)], restored.execute("PRAGMA integrity_check").fetchall())
                        self.assertEqual(before, list(restored.iterdump()))

    def test_savepoint_preserves_outer_transaction_and_allows_retries(self):
        for step in (TASK, MENU):
            with self.subTest(step=step):
                db = self.database()
                db.isolation_level = None
                remove_group(db, TASK_IDS)
                custom_menu(db, "/task/center")
                before = state(db)
                self.assertTrue(apply_statements(db, script(step)))
                self.assertEqual(before, state(db))
                db.execute("UPDATE tb_menu SET path='/custom/reports' WHERE id=981")
                before = state(db)
                db.execute("BEGIN IMMEDIATE")
                self.assertEqual([], apply_statements(db, script(step)))
                self.assertTrue(db.in_transaction)
                db.rollback()
                self.assertEqual(before, state(db))
                self.assertEqual([], apply_statements(db, script(step)))
                self.assertEqual(4, db.execute(f"SELECT count(*) FROM tb_menu WHERE id IN {TASK_IDS}").fetchone()[0])
                self.unchanged(db, TASK, MENU)

    def test_failed_first_step_blocks_chained_import_and_preserves_old_schema(self):
        for problem in ("nonempty", "index", "name", "grant"):
            with self.subTest(problem=problem):
                db = self.database()
                db.isolation_level = None
                remove_group(db, TASK_IDS)
                custom_menu(db, "/custom/reports")
                if problem == "nonempty":
                    db.execute("CREATE TABLE tb_export_task(id INTEGER PRIMARY KEY,detail TEXT)")
                    db.execute("INSERT INTO tb_export_task VALUES(8,'preserved')")
                elif problem == "index":
                    db.executescript("DROP TABLE tb_biz_task; CREATE TABLE tb_biz_task(id INTEGER PRIMARY KEY);")
                elif problem == "name":
                    db.execute("UPDATE tb_menu SET menu_name='task.action.control' WHERE id=981")
                else:
                    db.execute("CREATE TRIGGER stop_grant BEFORE INSERT ON tb_role_menu WHEN new.menu_id=801 "
                               "BEGIN SELECT RAISE(ABORT,'write failed'); END")
                before = list(db.iterdump())
                for outer in (True, False):
                    with self.subTest(outer=outer):
                        errors = apply_statements(db, script(TASK) + "\n" + script(MENU), outer)
                        self.assertTrue(errors)
                        self.assertFalse(db.in_transaction)
                        self.assertEqual(before, list(db.iterdump()))

    def test_stopping_on_error_keeps_the_callers_rollback_available(self):
        for step in (TASK, MENU):
            for problem in ("name", "grant"):
                with self.subTest(step=step, problem=problem):
                    db = self.database()
                    db.isolation_level = None
                    remove_group(db, TASK_IDS)
                    custom_menu(db, "/custom/reports")
                    if problem == "name":
                        db.execute("UPDATE tb_menu SET menu_name='task.center.title' WHERE id=981")
                    else:
                        db.execute("CREATE TRIGGER stop_grant BEFORE INSERT ON tb_role_menu WHEN new.menu_id=801 "
                                   "BEGIN SELECT RAISE(ABORT,'write failed'); END")
                    before = list(db.iterdump())
                    with self.assertRaises(sqlite3.IntegrityError):
                        upgrade(db, step)
                    self.assertTrue(db.in_transaction)
                    db.rollback()
                    self.assertEqual(before, list(db.iterdump()))

    def test_script_guards_match_each_dialect_name_and_path_contract(self):
        # Only inspect non-SQLite source. Real collations remain the responsibility of the target engine.
        for dialect in ("mysql", "postgresql", "sqlite"):
            for step in (TASK, MENU):
                with self.subTest(dialect=dialect, step=step):
                    text = (SQL / "migration" / dialect / step).read_text(encoding="utf-8")
                    joins = text.replace("temp.", "").split("SELECT 0 FROM tb_menu m JOIN vog_menu_plan p")
                    self.assertEqual(2, len(joins))
                    guard = " ".join(joins[1].split(";", 1)[0].split("UNION ALL", 1)[0].split())
                    new = "p.id IN (800, 801, 80101, 80102)" if step == TASK else "p.id NOT IN (500, 600)"
                    self.assertEqual("ON (p.id IN (601, 602, 800, 801) AND m.path = p.path "
                                     "AND (p.source_id IS NULL OR m.id <> p.source_id)) "
                                     f"OR ({new} AND p.source_id IS NULL AND m.menu_name = p.menu_name)", guard)
                    self.assertNotIn("DROP TABLE IF EXISTS tb_export_task", joins[0].replace("`", ""))
                    self.assertNotIn("UPDATE tb_role_menu", joins[0])
                    self.assertNotIn("INSERT INTO tb_menu ", joins[0])

    def test_later_additive_schema_does_not_change_migrated_role_contract(self):
        db = self.database()
        remove_group(db, TASK_IDS)
        upgrade(db, TASK)
        before = grants(db)
        catalog = "1.0.39-iptv-catalog.sql"
        upgrade(db, catalog)
        self.assertEqual(before, grants(db))
        self.assertEqual(7, db.execute("SELECT COUNT(*) FROM sqlite_master "
                                       "WHERE type='table' AND name GLOB 'tb_iptv_*'").fetchone()[0])
        db.execute("INSERT INTO tb_iptv_channel (channel_id,name,country_code) VALUES ('fixture','kept','CN')")
        self.unchanged(db, MENU, TASK, catalog)
        self.assertEqual([("fixture", "kept", "CN")], db.execute(
            "SELECT channel_id,name,country_code FROM tb_iptv_channel").fetchall())

    def test_unavailable_temp_schema_cannot_reach_persistent_namesakes(self):
        tables = ("vog_menu_plan", "vog_menu_guard", "vog_expected_roles", "vog_ready_menu")
        for denied in (*tables, "all"):
            for step in (TASK, MENU):
                with self.subTest(denied=denied, step=step):
                    db = self.database()
                    db.isolation_level = None
                    remove_group(db, TASK_IDS)
                    for table in tables:
                        db.execute(f"CREATE TABLE main.{table}(id INTEGER PRIMARY KEY, value TEXT)")
                        db.execute(f"INSERT INTO main.{table} VALUES(7,'preserve')")
                    db.executescript("CREATE TABLE tb_export_task(id INTEGER PRIMARY KEY);"
                                     "INSERT INTO tb_export_task VALUES(9);")
                    before = list(db.iterdump())

                    def deny_create(action, name, column, schema, origin):
                        if action in (sqlite3.SQLITE_CREATE_TEMP_TABLE, sqlite3.SQLITE_CREATE_TEMP_VIEW) and denied in ("all", name):
                            return sqlite3.SQLITE_DENY
                        return sqlite3.SQLITE_OK

                    db.set_authorizer(deny_create)
                    errors = apply_statements(db, script(step))
                    db.set_authorizer(None)
                    self.assertTrue(errors, "a denied temporary table cannot be treated as successful")
                    self.assertFalse(db.in_transaction)
                    # iterdump uses unqualified table names. Copy only main, so temp cannot shadow its namesakes.
                    original = sqlite3.connect(":memory:")
                    self.addCleanup(original.close)
                    db.backup(original, name="main")
                    self.assertEqual(before, list(original.iterdump()))

    def test_unplanned_grant_rolls_back_the_entire_menu_upgrade(self):
        for step in (TASK, MENU):
            with self.subTest(step=step):
                db = self.database()
                db.isolation_level = None
                remove_group(db, TASK_IDS)
                db.executescript("""
                    CREATE TRIGGER fixture_bad_grant AFTER INSERT ON tb_role_menu
                    WHEN new.role_id=1 AND new.menu_id=801
                    BEGIN
                        INSERT INTO tb_role_menu(role_id,menu_id) VALUES(2,80102);
                    END;
                """)
                before = list(db.iterdump())
                errors = apply_statements(db, script(step))
                self.assertTrue(errors, "unexpected control grant should reject the entire upgrade")
                self.assertFalse(db.in_transaction)
                self.assertEqual(before, list(db.iterdump()))

    def test_temp_failure_still_rolls_back_if_legacy_grant_columns_are_nullable(self):
        for step in (TASK, MENU):
            with self.subTest(step=step):
                db = self.database()
                db.isolation_level = None
                remove_group(db, TASK_IDS)
                db.executescript("""
                    ALTER TABLE tb_role_menu RENAME TO original_grants;
                    CREATE TABLE tb_role_menu(id INTEGER PRIMARY KEY, role_id INTEGER, menu_id INTEGER);
                    INSERT INTO tb_role_menu SELECT id,role_id,menu_id FROM original_grants;
                    CREATE TABLE tb_export_task(id INTEGER PRIMARY KEY);
                    INSERT INTO tb_export_task VALUES(9);
                """)
                before = list(db.iterdump())
                db.set_authorizer(lambda action, *_: sqlite3.SQLITE_DENY if action == sqlite3.SQLITE_CREATE_TEMP_TABLE
                                  else sqlite3.SQLITE_OK)
                errors = apply_statements(db, script(step))
                db.set_authorizer(None)
                self.assertIn("not authorized", errors)
                self.assertFalse(any("tb_role_menu.id" in error for error in errors),
                                 "the guard must not attempt to write synthetic grants")
                self.assertFalse(db.in_transaction)
                self.assertEqual(before, list(db.iterdump()))

    def test_invalid_business_schema_cannot_skip_the_final_rollback(self):
        for damage in ("DROP TABLE tb_role_menu", "ALTER TABLE tb_role_menu RENAME COLUMN role_id TO missing_role",
                       "ALTER TABLE tb_role_menu RENAME COLUMN menu_id TO missing_menu",
                       "ALTER TABLE tb_menu RENAME COLUMN path TO missing_path", "DROP TABLE tb_menu",
                       "DROP TABLE tb_role_menu; DROP TABLE tb_menu"):
            for step in (TASK, MENU):
                for mode in ("fresh", "repeat", "deny_temp"):
                    with self.subTest(damage=damage, step=step, mode=mode):
                        db = self.database()
                        db.isolation_level = None
                        if mode == "repeat":
                            upgrade(db, step)
                        remove_group(db, TASK_IDS)
                        db.executescript("""
                            CREATE TABLE tb_export_task(id INTEGER PRIMARY KEY, detail TEXT);
                            CREATE INDEX kept_index ON tb_export_task(detail);
                            INSERT INTO tb_export_task VALUES(7,'protected');
                        """)
                        db.executescript(damage)
                        before = list(db.iterdump())
                        if mode == "deny_temp":
                            db.set_authorizer(lambda action, *_: sqlite3.SQLITE_DENY
                                              if action == sqlite3.SQLITE_CREATE_TEMP_TABLE else sqlite3.SQLITE_OK)
                        errors = apply_statements(db, script(step))
                        db.set_authorizer(None)
                        self.assertTrue(errors)
                        self.assertFalse(db.in_transaction)
                        self.assertEqual(before, list(db.iterdump()))
                        if mode != "deny_temp":
                            self.assertTrue(any("vog_menu_guard.conflict_key" in error for error in errors))

    def test_rejected_legacy_import_does_not_depend_on_business_columns_or_temp_tables(self):
        for outer in (False, True):
            for layout in ("id_only", "legacy"):
                with self.subTest(outer=outer, layout=layout):
                    db = self.database()
                    db.isolation_level = None
                    db.executescript("""
                        CREATE TABLE tb_export_task(id INTEGER PRIMARY KEY, note TEXT);
                        CREATE INDEX idx_qa_note ON tb_export_task(note);
                        INSERT INTO tb_export_task VALUES(7,'must survive');
                        DROP TABLE tb_role_menu;
                        DROP TABLE tb_biz_task;
                    """)
                    if layout == "id_only":
                        db.executescript("CREATE TABLE tb_biz_task(id INTEGER PRIMARY KEY);"
                                         "INSERT INTO tb_biz_task VALUES(19);")
                    else:
                        db.executescript("DROP TABLE tb_biz_task_event; DROP TABLE tb_biz_task_execution;")
                    before = list(db.iterdump())
                    db.set_authorizer(lambda action, *_: sqlite3.SQLITE_DENY
                                      if action == sqlite3.SQLITE_CREATE_TEMP_TABLE else sqlite3.SQLITE_OK)
                    errors = apply_statements(db, script(TASK), outer)
                    db.set_authorizer(None)
                    self.assertTrue(errors)
                    self.assertFalse(db.in_transaction)
                    self.assertEqual(before, list(db.iterdump()))

    def test_existing_layout_rejects_missing_write_columns_before_moving_any_role(self):
        for step, layout in ((TASK, "task"), (MENU, "task"), (MENU, "cascade")):
            for table, column in (("tb_menu", "icon"), ("tb_menu", "sort_order"), ("tb_menu", "meta"),
                                  ("tb_menu", "menu_name"), ("tb_role_menu", "role_id")):
                for outer in (False, True):
                    with self.subTest(step=step, layout=layout, column=column, outer=outer):
                        db = self.database()
                        db.isolation_level = None
                        if layout == "task":
                            remove_group(db, CASCADE_IDS)
                            db.executescript("""
                                DELETE FROM tb_role_menu WHERE role_id=1 AND menu_id=80102;
                                INSERT INTO tb_role_menu(role_id,menu_id) VALUES(2,801),(21,80101),(22,80102);
                                UPDATE tb_menu SET status=0 WHERE id=80102;
                            """)
                            use_old_task_ids(db)
                        else:
                            use_old_cascade_root(db)
                            db.execute("INSERT INTO tb_role_menu(role_id,menu_id) VALUES(2,600),(2,601)")
                        db.execute(f"ALTER TABLE {table} RENAME COLUMN {column} TO missing_{column}")
                        attempted = []
                        db.create_function("track_write", 0, lambda: attempted.append(True))
                        for target in ("tb_menu", "tb_role_menu"):
                            for op in ("INSERT", "UPDATE", "DELETE"):
                                db.execute(f"CREATE TRIGGER track_{target}_{op} BEFORE {op} ON {target} "
                                           "BEGIN SELECT track_write(); END")
                        before = list(db.iterdump())
                        errors = apply_statements(db, script(step), outer)
                        self.assertTrue(errors)
                        self.assertFalse(db.in_transaction)
                        self.assertEqual(before, list(db.iterdump()))
                        self.assertEqual([], attempted, "preflight must precede all permission and menu writes")

    def test_unavailable_guard_prevents_all_business_writes(self):
        for denied in ("vog_menu_plan", "vog_menu_guard", "vog_expected_roles", "vog_ready_menu"):
            for step in (TASK, MENU):
                with self.subTest(step=step, denied=denied):
                    db = self.database()
                    db.isolation_level = None
                    remove_group(db, CASCADE_IDS)
                    use_old_task_ids(db)
                    attempted = []
                    db.create_function("track_write", 0, lambda: attempted.append(True))
                    for table in ("tb_menu", "tb_role_menu"):
                        db.execute(f"CREATE TRIGGER track_{table} BEFORE UPDATE ON {table} "
                                   "BEGIN SELECT track_write(); END")
                    before = list(db.iterdump())
                    db.set_authorizer(lambda action, name, *_: sqlite3.SQLITE_DENY
                                      if action in (sqlite3.SQLITE_CREATE_TEMP_TABLE, sqlite3.SQLITE_CREATE_TEMP_VIEW)
                                      and name == denied
                                      else sqlite3.SQLITE_OK)
                    errors = apply_statements(db, script(step))
                    db.set_authorizer(None)
                    self.assertTrue(errors)
                    self.assertEqual([], attempted)
                    self.assertFalse(db.in_transaction)
                    self.assertEqual(before, list(db.iterdump()))

    def test_clean_script_replay_preserves_all_rows_including_autoincrement_state(self):
        db = self.database()
        db.isolation_level = None
        before = list(db.iterdump())
        for outer in (False, True):
            for step in (TASK, MENU):
                with self.subTest(outer=outer, step=step):
                    self.assertEqual([], apply_statements(db, script(step), outer))
                    self.assertFalse(db.in_transaction)
                    self.assertEqual(before, list(db.iterdump()))

    def test_nonempty_export_is_never_dropped_by_direct_upgrade(self):
        db = self.database()
        remove_group(db, TASK_IDS)
        db.executescript("PRAGMA ignore_check_constraints=ON; CREATE TABLE tb_export_task(id INTEGER PRIMARY KEY);"
                         "INSERT INTO tb_export_task VALUES(8);")
        self.reject(db, TASK)
        db.execute("DELETE FROM tb_export_task")
        self.reject(db, TASK)
        db.execute("ALTER TABLE tb_export_task RENAME TO TB_EXPORT_TASK_MIXED")
        db.execute("ALTER TABLE TB_EXPORT_TASK_MIXED RENAME TO TB_EXPORT_TASK")
        self.reject(db, TASK)
        # Guarded removal of an empty legacy table is exercised by LegacyExportTaskRemovalTest.
        db = self.database()
        remove_group(db, TASK_IDS)
        upgrade(db, TASK)
        self.assertNotIn("tb_export_task", state(db))
        self.assertEqual(grants(self.seed), grants(db))
        self.unchanged(db, TASK, MENU)


if __name__ == "__main__":
    unittest.main()
