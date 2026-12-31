package io.github.lunasaw.voglander.repository.config;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

import javax.sql.DataSource;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.util.ReflectionTestUtils;

class SqliteHistoricalSafetyTest {

    private static final String SCHEMA_QUERY = "SELECT type, name, tbl_name, sql FROM sqlite_master ORDER BY type, name";

    @TempDir
    Path directory;

    @Test
    void missingSentinelRefusesWithoutWriting() throws Exception {
        assertLegacyDamageRefused("DROP TABLE tb_cascade_channel", "tb_cascade_channel");
    }

    @Test
    void missingDepartmentRefusesWithoutWriting() throws Exception {
        assertLegacyDamageRefused("DROP TABLE tb_dept", "tb_dept");
    }

    @Test
    void unrelatedTableCannotReplaceDepartment() throws Exception {
        DataSource source = legacy();
        JdbcTemplate db = new JdbcTemplate(source);
        var initialTables = SqliteTestSchema.userTables(source);
        db.execute("DROP TABLE tb_dept");
        db.execute("CREATE TABLE tb_unrelated (id INTEGER PRIMARY KEY)");
        assertEquals(initialTables.size(), SqliteTestSchema.userTables(source).size());

        assertRefusesWithoutWriting(source, "tb_dept");
    }

    @Test
    void missingEmailColumnRefusesWithoutWriting() throws Exception {
        assertLegacyDamageRefused("ALTER TABLE tb_user DROP COLUMN email", "tb_user", "email");
    }

    @Test
    void missingUsernameIndexRefusesWithoutWriting() throws Exception {
        assertLegacyDamageRefused("DROP INDEX uk_username", "uk_username");
    }

    @Test
    void nonUniqueUsernameIndexRefusesWithoutWriting() throws Exception {
        assertUsernameIndexDamageRefused("CREATE INDEX uk_username ON tb_user (username)");
    }

    @Test
    void usernameIndexOnWrongColumnRefusesWithoutWriting() throws Exception {
        assertUsernameIndexDamageRefused("CREATE UNIQUE INDEX uk_username ON tb_user (email)");
    }

    @Test
    void unrelatedEmptyTableDoesNotMakeDatabaseEmpty() throws Exception {
        DataSource source = dataSource(directory.resolve("unknown.db"));
        new JdbcTemplate(source).execute("CREATE TABLE external_archive (id INTEGER PRIMARY KEY)");
        assertTrue(SqliteTestSchema.userTables(source).isEmpty());

        assertRefusesWithoutWriting(source, "external_archive");
    }

    @Test
    void damagedTaskSchemaRefusesBeforeLaterMigrations() throws Exception {
        DataSource source = legacy();
        var taskMigrator = new SqliteBusinessTaskSchemaMigrator();
        taskMigrator.setDataSource(source);
        taskMigrator.migrate();
        JdbcTemplate db = new JdbcTemplate(source);
        db.execute("DROP INDEX uk_biz_task_task_id");

        assertRefusesWithoutWriting(source, "uk_biz_task_task_id");
    }

    @Test
    void restoresHealthyBackupAndPreservesHistoryAcrossTwoStarts() throws Exception {
        DataSource source = legacy();
        JdbcTemplate original = new JdbcTemplate(source);
        History expected = history(original);
        Path backup = directory.resolve("healthy-backup.db");
        original.execute("VACUUM INTO '" + backup.toString().replace("'", "''") + "'");
        original.execute("DROP TABLE tb_cascade_channel");
        assertRefusesWithoutWriting(source, "tb_cascade_channel");

        Path restoredPath = Files.copy(backup, directory.resolve("restored.db"));
        DataSource restoredSource = dataSource(restoredPath);
        JdbcTemplate restored = new JdbcTemplate(restoredSource);
        assertEquals(expected, history(restored));

        start(restoredSource);
        assertEquals(expected, history(restored));
        assertEquals(SqliteTestSchema.historicalTables(), SqliteTestSchema.userTables(restoredSource));
        assertIntegrity(restored);
        State upgraded = state(restored);

        start(restoredSource);
        assertEquals(upgraded, state(restored));
        assertIntegrity(restored);
    }

    @Test
    void unrelatedTableCannotReplaceCurrentUserTable() throws Exception {
        var source = dataSource(directory.resolve("substitution.db"));
        start(source);
        var db = new JdbcTemplate(source);
        db.execute("DROP TABLE tb_user");
        db.execute("CREATE TABLE tb_unrelated(id INTEGER PRIMARY KEY)");
        assertEquals(SqliteTestSchema.authorityTables().size(), SqliteTestSchema.userTables(source).size());
        assertRefusesWithoutWriting(source, "tb_user");
    }

    @Test
    void legacySiteAddsTheCompleteRuntimeOnlyWhenEnabledAndKeepsItOnRestart() throws Exception {
        DataSource source = legacy();
        var db = new JdbcTemplate(source);
        var before = history(db);
        start(source);
        var expected = SqliteTestSchema.historicalTables();
        assertEquals(expected, SqliteTestSchema.userTables(source));

        var runtime = new SqliteVisionRuntimeSchemaMigrator(source, true);
        var delivery = new SqliteVisionOutboxDeliverySchemaMigrator(source, runtime);
        runtime.migrate();
        delivery.migrate();
        expected.addAll(SqliteTestSchema.visionRuntimeTables());
        assertEquals(expected, SqliteTestSchema.userTables(source));
        db.update("INSERT INTO tb_vision_pipeline_task_label(task_id, group_name, label_version) VALUES (?,?,?)",
            "retained", "history", 3);
        var upgraded = state(db);
        start(source);
        runtime.migrate();
        delivery.migrate();
        assertEquals(upgraded, state(db));
        assertEquals(before, history(db));
        assertEquals(3L, db.queryForObject(
            "SELECT label_version FROM tb_vision_pipeline_task_label WHERE task_id='retained'", Long.class));
    }

    @ParameterizedTest
    @CsvSource({
        "tb_vision_template_canvas,tb_vision_pipeline_task_label",
        "tb_vision_pipeline_task_label,tb_vision_pipeline_task_tag",
        "tb_vision_pipeline_task_tag,tb_vision_template_canvas"
    })
    void refusesEveryPartialCanvasGroupBeforeRepair(String first, String second) throws Exception {
        var source = dataSource(directory.resolve("partial.db"));
        start(source);
        var db = new JdbcTemplate(source);
        db.execute("DROP TABLE " + first);
        db.execute("CREATE TABLE tb_unrelated(id INTEGER PRIMARY KEY)");
        assertEquals(SqliteTestSchema.authorityTables().size(), SqliteTestSchema.userTables(source).size());
        assertRefusesWithoutWriting(source, first);

        db.execute("DROP TABLE " + second);
        assertRefusesWithoutWriting(source, first, second);
    }

    @Test
    void previouslyInitializedDatabaseKeepsSequencesOnRestart() {
        DataSource source = dataSource(directory.resolve("current.db"));
        start(source);
        JdbcTemplate db = new JdbcTemplate(source);
        State before = state(db);
        start(source);
        assertEquals(before, state(db));
    }

    @Test
    void missingCurrentImageTableIsNotMistakenForPreRelease() {
        DataSource source = dataSource(directory.resolve("current.db"));
        start(source);
        new JdbcTemplate(source).execute("DROP TABLE tb_image_asset");
        assertRefusesWithoutWriting(source, "tb_image_asset");
    }

    @Test
    void missingCascadeFenceCannotBeRecreatedUnderExistingTickets() {
        DataSource source = dataSource(directory.resolve("current.db"));
        start(source);
        new JdbcTemplate(source).execute("DROP TABLE tb_cascade_attempt_fence");
        assertRefusesWithoutWriting(source, "tb_cascade_attempt_fence");
    }

    @Test
    void viewOnlyDatabaseIsNotEmpty() {
        DataSource source = dataSource(directory.resolve("view.db"));
        new JdbcTemplate(source).execute("CREATE VIEW archive_view AS SELECT 1 AS id");
        assertRefusesWithoutWriting(source, "archive_view");
    }

    @Test
    void upgradesKnownPreReleaseImageFootprintThroughInitializer() throws Exception {
        DataSource source = legacy();
        var taskMigrator = new SqliteBusinessTaskSchemaMigrator();
        taskMigrator.setDataSource(source);
        taskMigrator.migrate();
        JdbcTemplate db = new JdbcTemplate(source);
        db.update("INSERT INTO schema_migration_history VALUES (?,CURRENT_TIMESTAMP)",
            SqliteImageSchemaMigrator.MIGRATION_KEY);
        db.execute("CREATE TABLE tb_image_collection_task(id INTEGER PRIMARY KEY)");
        db.execute("CREATE TABLE tb_image_collection_execution(id INTEGER PRIMARY KEY)");
        db.update("INSERT INTO tb_image_collection_task VALUES (1)");
        History before = history(db);
        start(source);
        assertEquals(before, history(db));
        var expected = SqliteTestSchema.historicalTables();
        expected.addAll(List.of("tb_image_collection_task", "tb_image_collection_execution"));
        assertEquals(expected, SqliteTestSchema.userTables(source));
        assertEquals(1, db.queryForObject("SELECT id FROM tb_image_collection_task", Integer.class));

        // A completed upgrade retains the obsolete tables. Their presence cannot excuse later data loss.
        // The current contract requires the runtime history key before checking the final table inventory.
        db.execute("DROP TABLE tb_image_collection_config");
        assertRefusesWithoutWriting(source, "tb_image_collection_config");
    }

    @Test
    void missingLatestTableAfterSuccessfulUpgradeIsNotAnOlderVersion() {
        DataSource source = dataSource(directory.resolve("current.db"));
        start(source);
        JdbcTemplate db = new JdbcTemplate(source);
        db.execute("DROP TABLE tb_cascade_media_lifecycle");
        assertRefusesWithoutWriting(source, "tb_cascade_media_lifecycle");
    }

    @Test
    void unknownUserVersionRefusesBeforeLegacyWrites() throws Exception {
        assertLegacyDamageRefused("PRAGMA user_version=999", "user_version");
    }

    @Test
    void foreignApplicationIdRefusesBeforeLegacyWrites() throws Exception {
        assertLegacyDamageRefused("PRAGMA application_id=12345", "application_id");
    }

    @Test
    void unknownMigrationKeyIsNotAnOlderRelease() throws Exception {
        DataSource source = legacy();
        JdbcTemplate db = new JdbcTemplate(source);
        db.execute("CREATE TABLE schema_migration_history (migration_key VARCHAR(128) PRIMARY KEY, applied_at DATETIME NOT NULL)");
        db.update("INSERT INTO schema_migration_history VALUES ('future-release', CURRENT_TIMESTAMP)");
        assertRefusesWithoutWriting(source, "schema_migration_history");
    }

    @Test
    void malformedMigrationHistoryRefusesBeforeLegacyWrites() throws Exception {
        assertLegacyDamageRefused("CREATE TABLE schema_migration_history (migration_key TEXT, applied_at DATETIME)",
            "schema_migration_history");
    }

    @Test
    void unrelatedIndexCannotOccupyNameOfFutureImageIndex() throws Exception {
        DataSource source = legacy();
        JdbcTemplate db = new JdbcTemplate(source);
        db.execute("CREATE TABLE external_archive (id INTEGER PRIMARY KEY)");
        db.execute("CREATE UNIQUE INDEX uk_image_asset_asset_id ON external_archive (id)");
        assertRefusesWithoutWriting(source, "uk_image_asset_asset_id");
    }

    @Test
    void viewCannotOccupyNameOfPendingTable() throws Exception {
        assertLegacyDamageRefused("CREATE VIEW tb_cascade_invite_ticket AS SELECT 1 AS id", "tb_cascade_invite_ticket");
    }

    @Test
    void failedImageStepCanResumeWithoutChangingHistory() throws Exception {
        DataSource source = legacy();
        JdbcTemplate db = new JdbcTemplate(source);
        var before = history(db);
        var broken = new SqliteImageSchemaMigrator();
        broken.setDataSource(source);
        ReflectionTestUtils.setField(broken, "migrationScript", "db/migration/sqlite/broken-image-migration.sql");
        var initializer = new SqliteSchemaInitializer();
        ReflectionTestUtils.setField(initializer, "dataSource", source);
        ReflectionTestUtils.setField(initializer, "imageSchemaMigrator", broken);
        assertThrows(IllegalStateException.class, initializer::initSchemaIfEmpty);
        assertEquals(before, history(db));
        assertEquals(SqliteTestSchema.taskTables(), SqliteTestSchema.userTables(source));
        assertEquals(List.of(SqliteBusinessTaskSchemaMigrator.MIGRATION_KEY),
            db.queryForList("SELECT migration_key FROM schema_migration_history", String.class));
        start(source);
        assertEquals(before, history(db));
        assertEquals(SqliteTestSchema.historicalTables(), SqliteTestSchema.userTables(source));
        assertIntegrity(db);
    }

    @Test
    void refusesUnauthorizedExportWithoutCreatingHistory() throws Exception {
        DataSource source = legacy();
        JdbcTemplate db = new JdbcTemplate(source);
        db.update("INSERT INTO tb_export_task(biz_id,format) VALUES('must-back-up','csv')");
        var exports = db.queryForList("SELECT * FROM tb_export_task");
        var before = state(db);
        assertThrows(IllegalStateException.class, () -> start(source));
        assertEquals(exports, db.queryForList("SELECT * FROM tb_export_task"));
        assertEquals(before, state(db));
    }

    @Test
    void onvifRunnerKeepsRoleAssignmentsAndSequencesOnRestart() {
        DataSource source = dataSource(directory.resolve("onvif.db"));
        start(source);
        var onvif = new SqliteOnvifSchemaMigrator(source);
        onvif.run(null);
        JdbcTemplate db = new JdbcTemplate(source);
        var assignments = db.queryForList("SELECT * FROM tb_role_menu ORDER BY id");
        var menu = db.queryForList("SELECT * FROM tb_menu ORDER BY id");
        var sequences = rowsIfPresent(db, "sqlite_sequence", "name");
        start(source);
        onvif.run(null);
        assertEquals(assignments, db.queryForList("SELECT * FROM tb_role_menu ORDER BY id"));
        assertEquals(menu, db.queryForList("SELECT * FROM tb_menu ORDER BY id"));
        assertEquals(sequences, rowsIfPresent(db, "sqlite_sequence", "name"));
    }

    private void assertLegacyDamageRefused(String sql, String... objects) throws Exception {
        DataSource source = legacy();
        new JdbcTemplate(source).execute(sql);
        assertRefusesWithoutWriting(source, objects);
    }

    private void assertUsernameIndexDamageRefused(String replacement) throws Exception {
        DataSource source = legacy();
        JdbcTemplate db = new JdbcTemplate(source);
        db.execute("DROP INDEX uk_username");
        db.execute(replacement);
        assertRefusesWithoutWriting(source, "uk_username");
    }

    private void assertRefusesWithoutWriting(DataSource source, String... objects) {
        JdbcTemplate db = new JdbcTemplate(source);
        State before = state(db);
        var failure = assertThrows(IllegalStateException.class, () -> start(source));
        String message = Objects.toString(failure.getMessage(), "").toLowerCase(Locale.ROOT);
        for (String object : objects) {
            assertTrue(message.contains(object), () -> "Expected schema difference for " + object + ": " + message);
        }
        assertEquals(before, state(db), "Rejected startup must leave schema, history and existing rows intact");
    }

    private DataSource legacy() throws Exception {
        DataSource source = dataSource(directory.resolve("legacy.db"));
        SqliteTestSchema.prepareLegacy(source);
        JdbcTemplate db = new JdbcTemplate(source);
        db.update("INSERT INTO tb_user (id, username, password, nickname, email, status) VALUES (?, ?, ?, ?, ?, ?)",
            701, "historical-user", "fixture-no-login", "Historical user", "fixture@example.test", 0);
        db.update("INSERT INTO tb_role (id, role_name, description) VALUES (?, ?, ?)",
            702, "Historical role", "Preserved assignment");
        db.update("INSERT INTO tb_user_role (id, user_id, role_id) VALUES (?, ?, ?)", 703, 701, 702);
        db.update("INSERT INTO tb_device (id, device_id, name, ip, port, server_ip, status) VALUES (?, ?, ?, ?, ?, ?, ?)",
            704, "historical-device", "Historical device", "192.0.2.1", 5060, "192.0.2.2", 1);
        return source;
    }

    private static DataSource dataSource(Path path) {
        return new DriverManagerDataSource("jdbc:sqlite:" + path);
    }

    private static void start(DataSource source) {
        var initializer = new SqliteSchemaInitializer();
        ReflectionTestUtils.setField(initializer, "dataSource", source);
        initializer.initSchemaIfEmpty();
    }

    private static void assertIntegrity(JdbcTemplate db) {
        assertEquals(List.of("ok"), db.queryForList("PRAGMA integrity_check", String.class));
        assertTrue(db.queryForList("PRAGMA foreign_key_check").isEmpty());
        assertEquals(0, db.queryForObject("""
            SELECT count(*) FROM tb_user_role ur
            LEFT JOIN tb_user u ON u.id = ur.user_id
            LEFT JOIN tb_role r ON r.id = ur.role_id
            WHERE u.id IS NULL OR r.id IS NULL
            """, Integer.class));
    }

    private static State state(JdbcTemplate db) {
        return new State(db.queryForList(SCHEMA_QUERY), history(db),
            rowsIfPresent(db, "schema_migration_history", "migration_key"),
            rowsIfPresent(db, "sqlite_sequence", "name"));
    }

    private static History history(JdbcTemplate db) {
        return new History(rowsIfPresent(db, "tb_user", "id"), rowsIfPresent(db, "tb_device", "id"),
            rowsIfPresent(db, "tb_role", "id"), rowsIfPresent(db, "tb_user_role", "id"));
    }

    private static List<Map<String, Object>> rowsIfPresent(JdbcTemplate db, String table, String order) {
        int count = db.queryForObject(
            "SELECT count(*) FROM sqlite_master WHERE type = 'table' AND name = ?", Integer.class, table);
        return count == 0 ? List.of() : db.queryForList("SELECT * FROM " + table + " ORDER BY " + order);
    }

    private record State(List<Map<String, Object>> schema, History history,
                         List<Map<String, Object>> migrations, List<Map<String, Object>> sequences) {}

    private record History(List<Map<String, Object>> users, List<Map<String, Object>> devices,
                           List<Map<String, Object>> roles, List<Map<String, Object>> assignments) {}
}
