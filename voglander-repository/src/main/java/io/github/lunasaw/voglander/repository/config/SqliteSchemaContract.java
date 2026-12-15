package io.github.lunasaw.voglander.repository.config;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;

/** Read-only preflight of the application database against the actual packaged SQLite schema. */
final class SqliteSchemaContract {

    // The original additive runtime scripts did not record a version. After one verified startup,
    // a missing last table must no longer look like a legitimate pending upgrade.
    static final String RUNTIME_KEY = "1.0.35-cascade-media-lifecycle";
    private static final String HISTORY = "schema_migration_history";
    private static final Set<String> TASK = Set.of("tb_biz_task", "tb_biz_task_execution", "tb_biz_task_event");
    private static final Set<String> IMAGE = Set.of("tb_image_asset", "tb_image_asset_source", "tb_image_collection_config");
    private static final Set<String> REGION = Set.of("tb_image_collection_region_scope", "tb_image_collection_region_setting");
    private static final Set<String> SETTINGS = Set.of("tb_business_setting_kv", "tb_onvif_network_setting");
    private static final Set<String> DISPATCH = Set.of("tb_image_collection_region_evaluation", "tb_image_collection_region_dispatch");
    private static final Set<String> FENCE = Set.of("tb_cascade_attempt_fence", "tb_cascade_peer_offer");
    private static final String TICKET = "tb_cascade_invite_ticket";
    private static final String MEDIA = "tb_cascade_media_lifecycle";
    private static final String RULE = "tb_image_collection_region_rule";

    private final Map<String, Table> required;
    private final Set<String> core;

    private SqliteSchemaContract(Map<String, Table> required) {
        this.required = required;
        this.core = new TreeSet<>(required.keySet());
        for (var group : List.of(TASK, IMAGE, REGION, SETTINGS, DISPATCH, FENCE, Set.of(TICKET, MEDIA, RULE, HISTORY))) {
            core.removeAll(group);
        }
    }

    // Use SQLite itself to interpret the shipped DDL, including implicit unique indexes. This private,
    // empty in-memory connection never receives application rows or the application's JDBC URL.
    static SqliteSchemaContract fromScripts(ResourceDatabasePopulator initial, ResourceDatabasePopulator runtime)
        throws SQLException {
        try (Connection reference = DriverManager.getConnection("jdbc:sqlite::memory:")) {
            initial.populate(reference);
            runtime.populate(reference);
            SqliteBusinessTaskSchemaMigrator.ensureHistoryTable(reference);
            var tables = new LinkedHashMap<String, Table>();
            for (String name : tables(reference)) {
                tables.put(name, Table.read(reference, name));
            }
            return new SqliteSchemaContract(tables);
        }
    }

    static boolean isEmpty(Connection connection) throws SQLException {
        // No Voglander SQLite release sets these header fields. Reject unknown formats even when
        // existing core table names happen to match the current distribution.
        try (var statement = connection.createStatement();
            var rows = statement.executeQuery("SELECT user_version, application_id, NOT EXISTS "
                + "(SELECT 1 FROM main.sqlite_master) FROM pragma_user_version, pragma_application_id")) {
            if (!rows.next() || rows.getInt(1) != 0 || rows.getInt(2) != 0) {
                throw incompatible("未知 user_version 或 application_id");
            }
            // Views, triggers, unrelated tables and remnants such as sqlite_sequence disqualify a file.
            return rows.getBoolean(3);
        }
    }

    void verifyBeforeMigration(Connection connection) throws SQLException {
        Set<String> actual = tables(connection);
        Set<String> expected = new TreeSet<>(core);
        if (Collections.disjoint(actual, core)) {
            try (var statement = connection.createStatement();
                var rows = statement.executeQuery("SELECT name FROM main.sqlite_master ORDER BY name LIMIT 1")) {
                throw incompatible("无法识别已有对象 " + (rows.next() ? rows.getString(1) : "user_version/application_id"));
            }
        }

        verifyObjectNames(connection);

        // 1.0.8 carries tb_export_task. A completed group may never disappear under its migration key.
        Set<String> history = migrationKeys(connection, actual);
        boolean taskApplied = history.contains(SqliteBusinessTaskSchemaMigrator.MIGRATION_KEY);
        boolean imageApplied = history.contains(SqliteImageSchemaMigrator.MIGRATION_KEY);
        if (imageApplied && !taskApplied) {
            throw incompatible(HISTORY + " 缺少 " + SqliteBusinessTaskSchemaMigrator.MIGRATION_KEY);
        }
        if (history.contains(RUNTIME_KEY)) {
            if (!imageApplied) throw incompatible(HISTORY + " 缺少 " + SqliteImageSchemaMigrator.MIGRATION_KEY);
            verify(connection, required.keySet(), actual);
            return;
        }

        boolean laterVersion = !Collections.disjoint(actual, REGION) || !Collections.disjoint(actual, SETTINGS)
            || !Collections.disjoint(actual, DISPATCH) || !Collections.disjoint(actual, FENCE)
            || actual.contains(RULE) || actual.contains(TICKET) || actual.contains(MEDIA);
        boolean preRelease = imageApplied && !laterVersion && !actual.contains("tb_image_collection_config")
            && actual.containsAll(Set.of("tb_image_collection_task", "tb_image_collection_execution"));
        if (taskApplied || laterVersion || !actual.contains("tb_export_task") || !Collections.disjoint(actual, TASK)
            || !Collections.disjoint(actual, IMAGE)) {
            expected.addAll(TASK);
        }
        if (!preRelease && (imageApplied || laterVersion || !Collections.disjoint(actual, IMAGE))) {
            expected.addAll(IMAGE);
        }

        // Older additive versions have no runtime history key. Accept a missing later group, never a partial group
        // or a missing prerequisite of an already installed version.
        if (actual.contains(MEDIA)) expected.add(TICKET);
        if (actual.contains(TICKET) || actual.contains(MEDIA) || !Collections.disjoint(actual, FENCE)) {
            expected.addAll(FENCE);
        }
        if (!Collections.disjoint(actual, DISPATCH)) {
            expected.addAll(DISPATCH);
            expected.add(RULE);
        }
        if (actual.contains(RULE) || !Collections.disjoint(actual, DISPATCH) || !Collections.disjoint(actual, SETTINGS)) {
            expected.addAll(REGION);
            expected.add("tb_business_setting_kv");
        }
        if (actual.contains("tb_image_collection_region_setting")) expected.add("tb_image_collection_region_scope");
        if (actual.contains(TICKET) || actual.contains(MEDIA)) {
            expected.addAll(SETTINGS);
            expected.addAll(DISPATCH);
            expected.add(RULE);
            expected.addAll(REGION);
        }
        verify(connection, expected, actual);
    }

    void verifyAndRecordRuntime(Connection connection) throws SQLException {
        verify(connection, required.keySet(), tables(connection));
        try (var insert = connection.prepareStatement("""
            INSERT INTO schema_migration_history(migration_key, applied_at)
            SELECT ?, CURRENT_TIMESTAMP WHERE NOT EXISTS
                (SELECT 1 FROM schema_migration_history WHERE migration_key=?)
            """)) {
            insert.setString(1, RUNTIME_KEY);
            insert.setString(2, RUNTIME_KEY);
            insert.executeUpdate();
        }
    }

    // SQLite shares the name space for tables, views and indexes. IF NOT EXISTS may silently
    // skip an index belonging to an unrelated table after an earlier migration already committed.
    private void verifyObjectNames(Connection connection) throws SQLException {
        var owners = new LinkedHashMap<String, String>();
        required.forEach((table, shape) -> {
            owners.put(table, table);
            shape.indexes.keySet().forEach(index -> owners.put(index, table));
        });
        try (var statement = connection.createStatement();
            var rows = statement.executeQuery("SELECT type, name, tbl_name FROM main.sqlite_master WHERE type <> 'trigger'")) {
            while (rows.next()) {
                String name = rows.getString(2);
                String owner = owners.get(name.toLowerCase(java.util.Locale.ROOT));
                if (owner == null) continue;
                String type = owner.equals(name) ? "table" : "index";
                if (!type.equals(rows.getString(1)) || !owner.equals(rows.getString(3))) {
                    throw incompatible("对象名称冲突 " + name);
                }
            }
        }
    }

    private void verify(Connection connection, Set<String> expected, Set<String> actual) throws SQLException {
        var missing = new TreeSet<>(expected);
        missing.removeAll(actual);
        if (!missing.isEmpty()) throw incompatible("缺表 " + missing);
        for (var entry : required.entrySet()) {
            String name = entry.getKey();
            if (actual.contains(name)) entry.getValue().verify(name, Table.read(connection, name));
        }
    }

    private static Set<String> tables(Connection connection) throws SQLException {
        var names = new TreeSet<String>();
        try (var statement = connection.createStatement();
            var rows = statement.executeQuery("SELECT name FROM main.sqlite_master WHERE type='table' AND name NOT GLOB 'sqlite_*'")) {
            while (rows.next()) names.add(rows.getString(1));
        }
        return names;
    }

    private static Set<String> migrationKeys(Connection connection, Set<String> actual) throws SQLException {
        if (!actual.contains(HISTORY)) return Set.of();
        var keys = new TreeSet<String>();
        try (var statement = connection.createStatement();
            var rows = statement.executeQuery("SELECT migration_key,applied_at FROM schema_migration_history")) {
            while (rows.next()) {
                String key = rows.getString(1);
                if ((!SqliteBusinessTaskSchemaMigrator.MIGRATION_KEY.equals(key)
                    && !SqliteImageSchemaMigrator.MIGRATION_KEY.equals(key) && !RUNTIME_KEY.equals(key))
                    || rows.getString(2) == null || !keys.add(key)) {
                    throw incompatible(HISTORY + " 存在未知或无效迁移记录");
                }
            }
        } catch (SQLException e) {
            throw new IllegalStateException("SQLite 迁移历史不完整 " + HISTORY, e);
        }
        return keys;
    }

    private record Table(Map<String, List<String>> columns, Map<String, List<String>> indexes, String constraints) {
        static Table read(Connection connection, String name) throws SQLException {
            var columns = attributes(connection, """
                SELECT name, upper(type), "notnull", pk, hidden,
                       CASE WHEN upper(dflt_value)='NULL' THEN NULL ELSE dflt_value END
                FROM pragma_table_xinfo(?)
                """, name);
            var indexes = attributes(connection, """
                SELECT i.name, i."unique", i.origin, i.partial, x.name, x.desc, x.coll
                FROM pragma_index_list(?) i JOIN pragma_index_xinfo(i.name) x ON x.key=1
                ORDER BY i.name, x.seqno
                """, name);
            try (var statement = connection.prepareStatement("SELECT sql FROM main.sqlite_master WHERE type='table' AND name=?")) {
                statement.setString(1, name);
                try (var result = statement.executeQuery()) {
                    result.next();
                    String ddl = result.getString(1);
                    // CHECK expressions are not exposed by the metadata pragmas. The constrained
                    // settings and cascade tables use the same declaration in fresh and upgrade scripts.
                    String constraints = ddl.contains("CHECK") ? ddl.replaceAll("\\s+", " ") : null;
                    return new Table(columns, indexes, constraints);
                }
            }
        }

        private static Map<String, List<String>> attributes(Connection connection, String sql, String name) throws SQLException {
            var values = new LinkedHashMap<String, List<String>>();
            try (var statement = connection.prepareStatement(sql)) {
                statement.setString(1, name);
                try (var rows = statement.executeQuery()) {
                    int width = rows.getMetaData().getColumnCount();
                    while (rows.next()) {
                        var attributes = values.computeIfAbsent(rows.getString(1), key -> new ArrayList<>());
                        for (int i = 2; i <= width; i++) attributes.add(rows.getString(i));
                    }
                }
            }
            return values;
        }

        void verify(String name, Table actual) {
            columns.forEach((column, shape) -> {
                if (!shape.equals(actual.columns.get(column))) throw incompatible("列 " + name + "." + column);
            });
            indexes.forEach((index, shape) -> {
                if (!shape.equals(actual.indexes.get(index))) throw incompatible("索引 " + name + "." + index);
            });
            if (constraints != null && !constraints.equals(actual.constraints)) throw incompatible("约束 " + name);
        }
    }

    private static IllegalStateException incompatible(String difference) {
        return new IllegalStateException("SQLite 结构不兼容，已停止初始化，请核对备份和迁移版本。差异为 " + difference);
    }
}
