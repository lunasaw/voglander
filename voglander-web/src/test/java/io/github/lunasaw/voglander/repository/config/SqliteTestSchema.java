package io.github.lunasaw.voglander.repository.config;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Pattern;

import javax.sql.DataSource;

import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;

public final class SqliteTestSchema {

    private static final String LEGACY = "db/legacy-1.0.8.sql";
    private static final Pattern AUTHORITY_TABLE = Pattern.compile(
        "(?im)^\\s*CREATE[ \\t]+TABLE[ \\t]+(?:IF[ \\t]+NOT[ \\t]+EXISTS[ \\t]+)?"
            + "[`\"\\[]?(tb_[a-z0-9_]+)[`\"\\]]?(?=\\s|\\()");

    private SqliteTestSchema() {
    }

    static void prepareLegacy(DataSource source) throws Exception {
        new ResourceDatabasePopulator(new ClassPathResource(LEGACY)).execute(source);
        assertEquals(21, userTables(source).size());
        assertEquals(tablesFrom(LEGACY), userTables(source));
    }

    static Set<String> taskTables() throws IOException {
        Set<String> names = tablesFrom(LEGACY, "db/migration/sqlite/1.0.9-durable-business-task-engine.sql");
        names.remove("tb_export_task");
        return names;
    }

    static Set<String> imageTables() throws IOException {
        Set<String> names = taskTables();
        names.addAll(tablesFrom("db/migration/sqlite/1.0.9-image-asset-collection.sql",
            "db/migration/sqlite/1.0.19-image-collection-region.sql",
            "db/migration/sqlite/1.0.20-image-collection-region-settings.sql"));
        return names;
    }

    static Set<String> userTables(DataSource ds) throws Exception {
        Set<String> tables = new TreeSet<>();
        String sql = "SELECT name FROM sqlite_master WHERE type='table' AND substr(name, 1, 3)='tb_'";
        try (Connection conn = ds.getConnection();
            Statement stmt = conn.createStatement();
            ResultSet rs = stmt.executeQuery(sql)) {
            while (rs.next()) tables.add(rs.getString(1));
        }
        return tables;
    }

    // Discover declarations independently of the SQL parser/initializer under test.
    static List<String> declaredTables(String sql) {
        return AUTHORITY_TABLE.matcher(sql).results().map(match -> match.group(1)).toList();
    }

    private static Set<String> tablesFrom(String... scripts) throws IOException {
        Set<String> names = new TreeSet<>();
        for (String source : scripts) {
            try (var input = new ClassPathResource(source).getInputStream()) {
                names.addAll(declaredTables(new String(input.readAllBytes(), StandardCharsets.UTF_8)));
            }
        }
        return names;
    }

    // Existing databases never run the install script. Derive their inventory from 1.0.8 and the
    // actual incremental chain, independently of any tables subsequently added to the installer.
    static Set<String> historicalTables() throws IOException {
        return applySharedMigrations(imageTables());
    }

    private static Set<String> applySharedMigrations(Set<String> names) throws IOException {
        names.addAll(tablesFrom("db/migration/sqlite/1.0.21-business-runtime-settings.sql",
            "db/migration/sqlite/1.0.22-image-collection-region-rule.sql",
            "db/migration/sqlite/1.0.23-image-collection-region-dispatch.sql",
            "db/migration/sqlite/1.0.24-onvif-network-settings.sql",
            "db/migration/sqlite/1.0.28-cascade-attempt-fence.sql",
            "db/migration/sqlite/1.0.30-cascade-invite-ticket.sql",
            "db/migration/sqlite/1.0.35-cascade-media-lifecycle.sql",
            "db/migration/sqlite/1.0.36-stream-proxy-lifecycle.sql",
            "db/migration/sqlite/1.0.38-managed-cascade-pair.sql",
            "db/migration/sqlite/1.0.39-iptv-catalog.sql",
            "db/migration/sqlite/1.0.40-device-export.sql",
            "db/migration/sqlite/1.0.44-recording-archives.sql",
            "db/migration/sqlite/1.0.45-recording-plans.sql",
            "db/migration/sqlite/1.0.46-recording-storage.sql",
            "db/migration/sqlite/1.0.48-event-platform-prerequisites.sql",
            "db/migration/sqlite/1.0.49-device-events.sql",
            "db/migration/sqlite/1.0.55-monitoring.sql"));
        assertEquals(60, names.size(), "新增或移除权威业务表时须复核迁移范围");
        Set<String> leases = tablesFrom("db/migration/sqlite/1.0.51-event-subscription-lease.sql");
        assertEquals(Set.of("tb_event_subscription_lease"), leases);
        names.addAll(leases);
        assertEquals(61, names.size(), "系统订阅独立于原 60 张表");
        Set<String> removal = tablesFrom("db/migration/sqlite/1.0.52-event-subscription-deletion.sql");
        assertEquals(Set.of("tb_event_subscription_deletion"), removal);
        names.addAll(removal);
        assertEquals(62, names.size(), "删除顺序按属性单独持久化");
        Set<String> clocks = tablesFrom("db/migration/sqlite/1.0.53-event-subscription-clock.sql");
        assertEquals(Set.of("tb_event_subscription_clock"), clocks);
        names.addAll(clocks);
        assertEquals(63, names.size(), "已确认的删除时间与最新序号分开核验");
        Set<String> sequences = tablesFrom("db/migration/sqlite/1.0.54-event-subscription-sequence.sql");
        assertEquals(Set.of("tb_event_subscription_sequence"), sequences);
        names.addAll(sequences);
        assertEquals(64, names.size(), "各来源的可靠序号按范围独立保存");
        return names;
    }

    static Set<String> canvasTables() throws IOException {
        var names = tablesFrom("db/migration/sqlite/1.0.65-vision-template-canvas.sql");
        assertEquals(Set.of("tb_vision_template_canvas", "tb_vision_pipeline_task_label",
            "tb_vision_pipeline_task_tag"), names);
        return names;
    }

    static Set<String> authorityTables() throws IOException {
        var canvas = canvasTables();
        var install = imageTables();
        install.addAll(Set.of("tb_business_setting_kv", "tb_onvif_network_setting", "tb_monitoring_metric_snapshot"));
        install.addAll(canvas);
        var names = tablesFrom("db/voglander-sqlite.sql");
        assertEquals(install, names, "安装脚本必须精确覆盖历史基础表与画布三表");
        // Check the shared migration sequence against the same 60..64 milestones on both paths.
        names.removeAll(canvas);
        applySharedMigrations(names);
        names.addAll(canvas);
        assertEquals(67, names.size(), "新库在历史迁移集合之外还须包含画布、分组和标签表");
        return names;
    }

    /** Tables owned by the continuous runtime and its outbox, excluding the independent plugin registry. */
    public static Set<String> visionRuntimeTables() throws IOException {
        var names = tablesFrom("db/migration/sqlite/1.0.27-vision-plugin-events.sql",
            "db/migration/sqlite/1.0.60-vision-plugin-runtime.sql",
            "db/migration/sqlite/1.0.62-vision-outbox-delivery.sql",
            "db/migration/sqlite/1.0.63-vision-template.sql",
            "db/migration/sqlite/1.0.64-vision-template-draft.sql");
        assertEquals(Set.of("tb_vision_plugin_event_sequence", "tb_vision_plugin_event_execution",
            "tb_vision_plugin_event", "tb_vision_plugin_event_outbox", "tb_vision_pipeline_outbox_delivery",
            "tb_vision_pipeline_task", "tb_vision_pipeline_checkpoint", "tb_vision_pipeline_state",
            "tb_vision_pipeline_transition", "tb_vision_asset_retention_request", "tb_vision_orchestration",
            "tb_vision_orchestration_revision", "tb_vision_plugin_contract", "tb_vision_template_grant",
            "tb_vision_template_request", "tb_vision_template_draft"), names);
        names.addAll(canvasTables());
        return names;
    }
}
