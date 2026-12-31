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

import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;

/** Read-only preflight of the application database against the actual packaged SQLite schema. */
final class SqliteSchemaContract {

    // The original additive runtime scripts did not record a version. After one verified startup,
    // a missing last table must no longer look like a legitimate pending upgrade.
    static final String RUNTIME_KEY = "1.0.35-cascade-media-lifecycle";
    private static final String STREAM_PROXY_KEY = "1.0.36-stream-proxy-lifecycle";
    private static final String PUSH_PROXY_KEY = "1.0.37-push-proxy-insert-token";
    private static final String PAIR_KEY = "1.0.38-managed-cascade-pair";
    private static final String IPTV_KEY = "1.0.39-iptv-catalog";
    private static final String DEVICE_EXPORT_KEY = "1.0.40-device-export";
    private static final String ARCHIVE_KEY = "1.0.44-recording-archives";
    private static final String PLAN_KEY = "1.0.45-recording-plans";
    private static final String STORAGE_KEY = "1.0.46-recording-storage";
    private static final String EVENT_PREREQUISITES_KEY = "1.0.48-event-platform-prerequisites";
    private static final String DEVICE_EVENTS_KEY = "1.0.49-device-events";
    private static final String SUBSCRIPTION_LEASE_KEY = "1.0.51-event-subscription-lease";
    private static final String SUBSCRIPTION_DELETION_KEY = "1.0.52-event-subscription-deletion";
    private static final String SUBSCRIPTION_CLOCK_KEY = "1.0.53-event-subscription-clock";
    private static final String SUBSCRIPTION_SEQUENCE_KEY = "1.0.54-event-subscription-sequence";
    private static final String MONITORING_KEY = "1.0.55-monitoring-metrics";
    private static final String EVENT_ADMIN_ACL_KEY = "1.0.56-device-event-admin-acl";
    private static final Set<String> ADDITIVE_KEYS = Set.of(PAIR_KEY, IPTV_KEY, DEVICE_EXPORT_KEY, ARCHIVE_KEY, PLAN_KEY,
        STORAGE_KEY, EVENT_PREREQUISITES_KEY, DEVICE_EVENTS_KEY, SUBSCRIPTION_LEASE_KEY, SUBSCRIPTION_DELETION_KEY,
        SUBSCRIPTION_CLOCK_KEY, SUBSCRIPTION_SEQUENCE_KEY);
    private static final String PUSH_PROXY = "tb_push_proxy";
    private static final String PUSH_PROXY_INDEX = "uk_push_proxy_insert_token";
    private static final String ROLLBACK = "schema_migration_rollback";
    private static final String EVENT_MENU_KEY = "1.0.50-device-event-menu";
    private static final String HISTORY = "schema_migration_history";
    private static final String STREAM_PROXY_LIFECYCLE = "tb_stream_proxy_lifecycle";
    private static final Set<String> TASK = Set.of("tb_biz_task", "tb_biz_task_execution", "tb_biz_task_event");
    private static final Set<String> IMAGE = Set.of("tb_image_asset", "tb_image_asset_source", "tb_image_collection_config");
    private static final Set<String> REGION = Set.of("tb_image_collection_region_scope", "tb_image_collection_region_setting");
    private static final Set<String> SETTINGS = Set.of("tb_business_setting_kv", "tb_onvif_network_setting");
    // Monitoring was introduced as an additive runtime migration. It must remain optional
    // during the preflight of older databases and becomes mandatory after runtime migration.
    private static final Set<String> MONITORING = Set.of("tb_monitoring_metric_snapshot");
    // Present in fresh installs. Existing sites add these together when the optional vision runtime starts.
    private static final Set<String> VISION_CANVAS = Set.of("tb_vision_template_canvas",
        "tb_vision_pipeline_task_label", "tb_vision_pipeline_task_tag");
    private static final Set<String> DISPATCH = Set.of("tb_image_collection_region_evaluation", "tb_image_collection_region_dispatch");
    private static final Set<String> FENCE = Set.of("tb_cascade_attempt_fence", "tb_cascade_peer_offer");
    private static final String TICKET = "tb_cascade_invite_ticket";
    private static final String MEDIA = "tb_cascade_media_lifecycle";
    private static final String RULE = "tb_image_collection_region_rule";

    private final Map<String, Table> required;
    private final Set<String> core;
    private final Table streamProxyLifecycle;
    private final Map<String, String> streamProxyTriggers;

    private final List<AdditiveMigration> additions;
    private final Table pushProxyWithToken;
    private final Map<String, String> pushProxyTriggers;

    private SqliteSchemaContract(Map<String, Table> required, Table streamProxyLifecycle, Map<String, String> streamProxyTriggers,
                                 Table pushProxyWithToken, Map<String, String> pushProxyTriggers, List<AdditiveMigration> additions) {
        this.additions = additions;
        this.required = required;
        this.streamProxyLifecycle = streamProxyLifecycle;
        this.streamProxyTriggers = streamProxyTriggers;
        this.pushProxyWithToken = pushProxyWithToken;
        this.pushProxyTriggers = pushProxyTriggers;
        this.core = new TreeSet<>(required.keySet());
        for (var group : List.of(TASK, IMAGE, REGION, SETTINGS, DISPATCH, FENCE, MONITORING, VISION_CANVAS,
            Set.of(TICKET, MEDIA, RULE, HISTORY))) {
            core.removeAll(group);
        }
    }

    // Use SQLite itself to interpret the shipped DDL, including implicit unique indexes. This private,
    // empty in-memory connection never receives application rows or the application's JDBC URL.
    static SqliteSchemaContract fromScripts(ResourceDatabasePopulator initial, ResourceDatabasePopulator runtime,
                                            ResourceDatabasePopulator streamProxyScripts,
                                            ResourceDatabasePopulator pushProxyScripts,
                                            ResourceDatabasePopulator pairScripts,
                                            ResourceDatabasePopulator iptvScripts,
                                            ResourceDatabasePopulator deviceExportScripts) throws SQLException {
        try (Connection reference = DriverManager.getConnection("jdbc:sqlite::memory:")) {
            initial.populate(reference);
            runtime.populate(reference);
            SqliteBusinessTaskSchemaMigrator.ensureHistoryTable(reference);
            var tables = new LinkedHashMap<String, Table>();
            for (String name : tables(reference)) {
                tables.put(name, Table.read(reference, name));
            }
            streamProxyScripts.populate(reference);
            pushProxyScripts.populate(reference);
            var pair = AdditiveMigration.read(reference, PAIR_KEY, PUSH_PROXY_KEY, pairScripts,
                "tb_cascade_media_pair", "tb_cascade_receiver");
            var iptv = AdditiveMigration.read(reference, IPTV_KEY, PAIR_KEY, iptvScripts,
                "tb_iptv_channel", "tb_iptv_category", "tb_iptv_language", "tb_iptv_country",
                "tb_iptv_channel_category", "tb_iptv_channel_language", "tb_iptv_sync_log");
            var deviceExport = AdditiveMigration.read(reference, DEVICE_EXPORT_KEY, IPTV_KEY, deviceExportScripts,
                "tb_device_export");
            var archives = AdditiveMigration.read(reference, ARCHIVE_KEY, DEVICE_EXPORT_KEY,
                new ResourceDatabasePopulator(new ClassPathResource("db/migration/sqlite/1.0.44-recording-archives.sql")),
                "tb_recording_archive", "tb_recording_archive_scan");
            var plans = AdditiveMigration.read(reference, PLAN_KEY, ARCHIVE_KEY,
                new ResourceDatabasePopulator(new ClassPathResource("db/migration/sqlite/1.0.45-recording-plans.sql")),
                "tb_recording_plan", "tb_recording_run");
            var storage = AdditiveMigration.read(reference, STORAGE_KEY, PLAN_KEY,
                new ResourceDatabasePopulator(new ClassPathResource("db/migration/sqlite/1.0.46-recording-storage.sql")),
                "tb_recording_storage");
            var eventPrerequisites = AdditiveMigration.read(reference, EVENT_PREREQUISITES_KEY, STORAGE_KEY,
                new ResourceDatabasePopulator(new ClassPathResource("db/migration/sqlite/1.0.48-event-platform-prerequisites.sql")),
                "tb_device_registration_identity", "tb_channel_registration_identity", "tb_event_resource_acl");
            var deviceEvents = AdditiveMigration.read(reference, DEVICE_EVENTS_KEY, EVENT_PREREQUISITES_KEY,
                new ResourceDatabasePopulator(new ClassPathResource("db/migration/sqlite/1.0.49-device-events.sql")),
                "tb_event_source_state", "tb_event", "tb_event_signal");
            var subscriptionLease = AdditiveMigration.read(reference, SUBSCRIPTION_LEASE_KEY, DEVICE_EVENTS_KEY,
                new ResourceDatabasePopulator(new ClassPathResource("db/migration/sqlite/1.0.51-event-subscription-lease.sql")),
                "tb_event_subscription_lease");
            var subscriptionDeletion = AdditiveMigration.read(reference, SUBSCRIPTION_DELETION_KEY, SUBSCRIPTION_LEASE_KEY,
                new ResourceDatabasePopulator(new ClassPathResource("db/migration/sqlite/1.0.52-event-subscription-deletion.sql")),
                "tb_event_subscription_deletion");
            var subscriptionClock = AdditiveMigration.read(reference, SUBSCRIPTION_CLOCK_KEY, SUBSCRIPTION_DELETION_KEY,
                new ResourceDatabasePopulator(new ClassPathResource("db/migration/sqlite/1.0.53-event-subscription-clock.sql")),
                "tb_event_subscription_clock");
            var subscriptionSequence = AdditiveMigration.read(reference, SUBSCRIPTION_SEQUENCE_KEY, SUBSCRIPTION_CLOCK_KEY,
                new ResourceDatabasePopulator(new ClassPathResource("db/migration/sqlite/1.0.54-event-subscription-sequence.sql")),
                "tb_event_subscription_sequence");
            return new SqliteSchemaContract(tables, Table.read(reference, STREAM_PROXY_LIFECYCLE), streamProxyTriggers(reference),
                Table.read(reference, PUSH_PROXY), pushProxyTriggers(reference),
                List.of(pair, iptv, deviceExport, archives, plans, storage, eventPrerequisites, deviceEvents,
                    subscriptionLease, subscriptionDeletion, subscriptionClock, subscriptionSequence));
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
        if (!Collections.disjoint(actual, VISION_CANVAS)) expected.addAll(VISION_CANVAS);
        if (Collections.disjoint(actual, core)) {
            try (var statement = connection.createStatement();
                var rows = statement.executeQuery("SELECT name FROM main.sqlite_master ORDER BY name LIMIT 1")) {
                throw incompatible("无法识别已有对象 " + (rows.next() ? rows.getString(1) : "user_version/application_id"));
            }
        }

        verifyObjectNames(connection);

        // 1.0.8 carries tb_export_task. A completed group may never disappear under its migration key.
        Set<String> history = migrationKeys(connection, actual);
        verifyStreamProxyMigrationState(connection, actual, history);
        var pushState = verifyPushProxyMigrationState(connection, actual, history);
        boolean hasPrevious = pushState != PushProxyMigrationState.PENDING;
        for (var migration : additions) {
            hasPrevious = migration.verify(connection, actual, history, hasPrevious);
        }
        verifyDeviceEventAdminAclMigration(connection, history);
        boolean taskApplied = history.contains(SqliteBusinessTaskSchemaMigrator.MIGRATION_KEY);
        boolean imageApplied = history.contains(SqliteImageSchemaMigrator.MIGRATION_KEY);
        if (imageApplied && !taskApplied) {
            throw incompatible(HISTORY + " 缺少 " + SqliteBusinessTaskSchemaMigrator.MIGRATION_KEY);
        }
        if (history.contains(RUNTIME_KEY)) {
            if (!imageApplied) throw incompatible(HISTORY + " 缺少 " + SqliteImageSchemaMigrator.MIGRATION_KEY);
            // The 1.0.35 record predates monitoring. Verify any existing snapshot table now,
            // and require it unconditionally in verifyAndRecordRuntime after the additive script.
            expected.addAll(runtimeTables(actual));
            expected.removeAll(MONITORING);
            verify(connection, expected, actual);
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

    private Set<String> runtimeTables(Set<String> actual) {
        var expected = new TreeSet<>(required.keySet());
        if (Collections.disjoint(actual, VISION_CANVAS)) expected.removeAll(VISION_CANVAS);
        return expected;
    }

    void verifyAndRecordRuntime(Connection connection) throws SQLException {
        var actual = tables(connection);
        verify(connection, runtimeTables(actual), actual);
        recordMigration(connection, RUNTIME_KEY);
    }

    void migrateStreamProxyLifecycle(Connection connection, ResourceDatabasePopulator scripts) throws SQLException {
        var actual = tables(connection);
        var history = migrationKeys(connection, actual);
        if (verifyStreamProxyMigrationState(connection, actual, history)) {
            return;
        }
        scripts.populate(connection);
        verifyStreamProxyLifecycle(connection, streamProxyTriggers(connection));
        recordMigration(connection, STREAM_PROXY_KEY);
    }

    private boolean verifyStreamProxyMigrationState(Connection connection, Set<String> actual, Set<String> history) throws SQLException {
        var triggers = streamProxyTriggers(connection);
        if (!history.contains(STREAM_PROXY_KEY)) {
            if (actual.contains(STREAM_PROXY_LIFECYCLE) || !triggers.isEmpty()) {
                throw incompatible(STREAM_PROXY_LIFECYCLE + " 缺少迁移记录 " + STREAM_PROXY_KEY);
            }
            return false;
        }
        if (!history.contains(RUNTIME_KEY)) {
            throw incompatible(HISTORY + " 缺少 " + RUNTIME_KEY);
        }
        if (!actual.contains(STREAM_PROXY_LIFECYCLE)) {
            throw incompatible("缺表 " + STREAM_PROXY_LIFECYCLE);
        }
        if (!actual.contains("tb_stream_proxy")) {
            throw incompatible("缺表 tb_stream_proxy");
        }
        verifyStreamProxyLifecycle(connection, triggers);
        return true;
    }

    private void verifyStreamProxyLifecycle(Connection connection, Map<String, String> triggers) throws SQLException {
        streamProxyLifecycle.verify(STREAM_PROXY_LIFECYCLE, Table.read(connection, STREAM_PROXY_LIFECYCLE));
        if (!streamProxyTriggers.equals(triggers)) {
            throw incompatible(STREAM_PROXY_LIFECYCLE + " 触发器缺失或定义不匹配");
        }
        try (var statement = connection.createStatement();
            var rows = statement.executeQuery("""
                SELECT EXISTS (
                    SELECT 1 FROM tb_stream_proxy p
                    WHERE NOT EXISTS (SELECT 1 FROM tb_stream_proxy_lifecycle l WHERE l.proxy_id=p.id)
                ) OR EXISTS (
                    SELECT 1 FROM tb_stream_proxy_lifecycle l
                    WHERE typeof(l.generation) <> 'text' OR length(l.generation) NOT BETWEEN 1 AND 80
                        OR (l.operation_id IS NOT NULL AND
                            (typeof(l.operation_id) <> 'text' OR length(l.operation_id) NOT BETWEEN 1 AND 80))
                        OR NOT EXISTS (SELECT 1 FROM tb_stream_proxy p WHERE p.id=l.proxy_id)
                )
                """)) {
            if (rows.next() && rows.getBoolean(1)) {
                throw incompatible(STREAM_PROXY_LIFECYCLE + " 代次回填缺失或数据损坏");
            }
        }
    }

    void migratePushProxyInsertToken(Connection connection, ResourceDatabasePopulator script) throws SQLException {
        var actual = tables(connection);
        var history = migrationKeys(connection, actual);
        switch (verifyPushProxyMigrationState(connection, actual, history)) {
            case PENDING -> {
                script.populate(connection);
                verifyPushProxyInsertToken(connection, pushProxyTriggers(connection));
                if (recordMigration(connection, PUSH_PROXY_KEY) != 1) {
                    throw incompatible(HISTORY + " 未能登记 " + PUSH_PROXY_KEY);
                }
            }
            case ROLLED_BACK -> restorePushProxyMigrationRecord(connection);
            case APPLIED -> { }
        }
    }

    /** Additive groups have an ordered prerequisite, exact packaged structures and one atomic history entry. */
    private record AdditiveMigration(String key, String previous, ResourceDatabasePopulator script, Map<String, Table> shapes) {

        static AdditiveMigration read(Connection reference, String key, String previous, ResourceDatabasePopulator script,
                                      String... names) throws SQLException {
            script.populate(reference);
            var shapes = new LinkedHashMap<String, Table>();
            for (String name : names) shapes.put(name, Table.read(reference, name));
            return new AdditiveMigration(key, previous, script, shapes);
        }

        boolean verify(Connection connection, Set<String> actual, Set<String> history, boolean hasPrevious) throws SQLException {
            if (!history.contains(key)) {
                for (String name : shapes.keySet()) {
                    if (actual.contains(name)) throw incompatible(name + " 缺少迁移记录 " + key);
                }
                return false;
            }
            if (!hasPrevious) throw incompatible(HISTORY + " 缺少 " + previous);
            verifyTables(connection, actual);
            return true;
        }

        void verifyTables(Connection connection, Set<String> actual) throws SQLException {
            for (var entry : shapes.entrySet()) {
                String name = entry.getKey();
                if (!actual.contains(name)) throw incompatible("缺表 " + name);
                entry.getValue().verify(name, Table.read(connection, name));
            }
        }
    }

    void migrateAdditiveTables(Connection connection) throws SQLException {
        for (var migration : additions) {
            var actual = tables(connection);
            var history = migrationKeys(connection, actual);
            if (migration.verify(connection, actual, history, history.contains(migration.previous()))) continue;
            if (!history.contains(migration.previous())) throw incompatible(HISTORY + " 缺少 " + migration.previous());
            migration.script().populate(connection);
            migration.verifyTables(connection, tables(connection));
            if (recordMigration(connection, migration.key()) != 1) throw incompatible(HISTORY + " 未能登记 " + migration.key());
        }
    }

    /** Data and trigger migration for the built-in system-administrator event scope. */
    void migrateDeviceEventAdminAcl(Connection connection) throws SQLException {
        Set<String> actual = tables(connection);
        Set<String> history = migrationKeys(connection, actual);
        // The additive migrations must have completed by this point, even on a resumed upgrade.
        if (!history.contains(SUBSCRIPTION_SEQUENCE_KEY)) {
            throw incompatible(HISTORY + " 缺少 " + SUBSCRIPTION_SEQUENCE_KEY);
        }
        if (history.contains(EVENT_ADMIN_ACL_KEY)) {
            verifyDeviceEventAdminAclTriggers(connection);
            return;
        }
        var adminAcl = new ResourceDatabasePopulator(
            new ClassPathResource("db/migration/sqlite/" + EVENT_ADMIN_ACL_KEY + ".sql"));
        adminAcl.setSeparator("@@");
        adminAcl.populate(connection);
        verifyDeviceEventAdminAclTriggers(connection);
        if (recordMigration(connection, EVENT_ADMIN_ACL_KEY) != 1) {
            throw incompatible(HISTORY + " 未能登记 " + EVENT_ADMIN_ACL_KEY);
        }
    }

    private static void verifyDeviceEventAdminAclMigration(Connection connection, Set<String> history)
        throws SQLException {
        // AdditiveMigration already checked the sequence table and its record together.
        // A pending sequence upgrade must not hide damage to an installed ACL.
        if (history.contains(EVENT_ADMIN_ACL_KEY)) {
            verifyDeviceEventAdminAclTriggers(connection);
        } else if (!readTriggers(connection, "lower(name) GLOB 'trg_event_admin_acl_*'").isEmpty()) {
            throw incompatible("设备事件管理员默认授权触发器缺少迁移记录 " + EVENT_ADMIN_ACL_KEY);
        }
    }

    private static void verifyDeviceEventAdminAclTriggers(Connection connection) throws SQLException {
        Map<String, String> triggers = readTriggers(connection,
            "lower(name) GLOB 'trg_event_admin_acl_*'");
        Set<String> expected = Set.of(
            "trg_event_admin_acl_after_registration_insert",
            "trg_event_admin_acl_after_role_insert",
            "trg_event_admin_acl_after_role_enable");
        if (!triggers.keySet().equals(expected)) {
            throw incompatible("设备事件管理员默认授权触发器缺失或定义不完整");
        }
    }

    private enum PushProxyMigrationState {
        PENDING, APPLIED, ROLLED_BACK
    }

    private PushProxyMigrationState verifyPushProxyMigrationState(Connection connection, Set<String> actual,
                                                                  Set<String> history) throws SQLException {
        var triggers = pushProxyTriggers(connection);
        boolean applied = history.contains(PUSH_PROXY_KEY);
        boolean rolledBack = actual.contains(ROLLBACK) && hasPushProxyRollbackRecord(connection);
        if (applied && rolledBack) {
            throw incompatible(PUSH_PROXY_KEY + " 同时存在迁移和回退记录");
        }
        if (!applied && !rolledBack) {
            Table pushProxy = actual.contains(PUSH_PROXY) ? Table.read(connection, PUSH_PROXY) : null;
            if (!triggers.isEmpty() || (pushProxy != null
                && (pushProxy.columns.containsKey("insert_token") || pushProxy.indexes.containsKey(PUSH_PROXY_INDEX)))) {
                throw incompatible(PUSH_PROXY + " 缺少迁移记录 " + PUSH_PROXY_KEY);
            }
            return PushProxyMigrationState.PENDING;
        }
        if (!history.contains(STREAM_PROXY_KEY)) throw incompatible(HISTORY + " 缺少 " + STREAM_PROXY_KEY);
        if (!actual.contains(PUSH_PROXY)) throw incompatible("缺表 " + PUSH_PROXY);
        verifyPushProxyInsertToken(connection, triggers);
        return applied ? PushProxyMigrationState.APPLIED : PushProxyMigrationState.ROLLED_BACK;
    }

    private void verifyPushProxyInsertToken(Connection connection, Map<String, String> triggers) throws SQLException {
        pushProxyWithToken.verify(PUSH_PROXY, Table.read(connection, PUSH_PROXY));
        if (!pushProxyTriggers.equals(triggers)) {
            throw incompatible(PUSH_PROXY + " 插入标识触发器缺失或定义不匹配");
        }
        try (var statement = connection.createStatement();
            var rows = statement.executeQuery("""
                SELECT 1 FROM tb_push_proxy
                WHERE typeof(insert_token) <> 'text' OR length(insert_token) <> 32
                   OR length(CAST(insert_token AS BLOB)) <> 32 OR insert_token GLOB '*[^a-f0-9]*'
                LIMIT 1
                """)) {
            if (rows.next()) throw incompatible(PUSH_PROXY + " 插入标识回填缺失或数据损坏");
        }
    }

    private static boolean hasPushProxyRollbackRecord(Connection connection) throws SQLException {
        try (var statement = connection.prepareStatement(
            "SELECT applied_at FROM schema_migration_rollback WHERE migration_key=?")) {
            statement.setString(1, PUSH_PROXY_KEY);
            try (var rows = statement.executeQuery()) {
                if (!rows.next()) return false;
                if (rows.getString(1) == null || rows.next()) {
                    throw incompatible(ROLLBACK + " 存在无效回退记录");
                }
                return true;
            }
        }
    }

    private static void restorePushProxyMigrationRecord(Connection connection) throws SQLException {
        try (var restore = connection.prepareStatement("""
                INSERT INTO schema_migration_history(migration_key, applied_at)
                SELECT migration_key, applied_at FROM schema_migration_rollback WHERE migration_key=?
                """);
            var consume = connection.prepareStatement("DELETE FROM schema_migration_rollback WHERE migration_key=?")) {
            restore.setString(1, PUSH_PROXY_KEY);
            consume.setString(1, PUSH_PROXY_KEY);
            if (restore.executeUpdate() != 1 || consume.executeUpdate() != 1) {
                throw incompatible(ROLLBACK + " 恢复迁移记录未完成");
            }
        }
    }

    private static Map<String, String> pushProxyTriggers(Connection connection) throws SQLException {
        return readTriggers(connection, "tbl_name='tb_push_proxy' OR lower(name) GLOB 'trg_push_proxy_insert_token_*'");
    }

    private static Map<String, String> streamProxyTriggers(Connection connection) throws SQLException {
        return readTriggers(connection, "lower(name) GLOB 'trg_stream_proxy_lifecycle_*'");
    }

    private static Map<String, String> readTriggers(Connection connection, String filter) throws SQLException {
        var triggers = new LinkedHashMap<String, String>();
        try (var statement = connection.createStatement();
            var rows = statement.executeQuery(
                "SELECT name, tbl_name, sql FROM main.sqlite_master WHERE type='trigger' AND (" + filter + ")")) {
            while (rows.next()) {
                triggers.put(rows.getString(1), rows.getString(2) + ": " + rows.getString(3).replaceAll("\\s+", " ").strip());
            }
        }
        return triggers;
    }

    /** Data only. A recorded migration must never restore a later manual revocation. */
    boolean migrateDeviceEventMenu(Connection connection) throws SQLException {
        var history = migrationKeys(connection, tables(connection));
        if (history.contains(EVENT_MENU_KEY)) {
            return false;
        }
        if (!history.contains(DEVICE_EVENTS_KEY)) {
            throw incompatible(HISTORY + " 缺少 " + DEVICE_EVENTS_KEY);
        }
        try {
            new ResourceDatabasePopulator(new ClassPathResource("db/migration/sqlite/" + EVENT_MENU_KEY + ".sql"))
                .populate(connection);
        } catch (RuntimeException failure) {
            throw new IllegalStateException("设备事件菜单升级失败，检查目录、路径、组件、启用状态、ID 和角色关联冲突", failure);
        }
        if (!migrationKeys(connection, tables(connection)).contains(EVENT_MENU_KEY)) {
            throw incompatible(HISTORY + " 未能登记 " + EVENT_MENU_KEY);
        }
        return true;
    }

    private static int recordMigration(Connection connection, String key) throws SQLException {
        try (var insert = connection.prepareStatement("""
            INSERT INTO schema_migration_history(migration_key, applied_at)
            SELECT ?, CURRENT_TIMESTAMP WHERE NOT EXISTS
                (SELECT 1 FROM schema_migration_history WHERE migration_key=?)
            """)) {
            insert.setString(1, key);
            insert.setString(2, key);
            return insert.executeUpdate();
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
        owners.put(STREAM_PROXY_LIFECYCLE, STREAM_PROXY_LIFECYCLE);
        owners.put(PUSH_PROXY_INDEX, PUSH_PROXY);
        owners.put(ROLLBACK, ROLLBACK);
        for (var migration : additions) {
            migration.shapes().forEach((name, table) -> {
                owners.put(name, name);
                table.indexes().keySet().forEach(index -> owners.put(index, name));
            });
        }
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
                    && !SqliteImageSchemaMigrator.MIGRATION_KEY.equals(key) && !RUNTIME_KEY.equals(key)
                    && !STREAM_PROXY_KEY.equals(key) && !PUSH_PROXY_KEY.equals(key)
                    && !EVENT_MENU_KEY.equals(key) && !MONITORING_KEY.equals(key)
                    && !EVENT_ADMIN_ACL_KEY.equals(key)
                    && (key == null || !ADDITIVE_KEYS.contains(key)))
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
