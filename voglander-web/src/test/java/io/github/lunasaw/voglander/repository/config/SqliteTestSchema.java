package io.github.lunasaw.voglander.repository.config;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Pattern;

import javax.sql.DataSource;

import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;

final class SqliteTestSchema {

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

    private static Set<String> tablesFrom(String... scripts) throws IOException {
        // Discover declarations without executing the same SQL parser/initializer as the code under test.
        Set<String> names = new TreeSet<>();
        for (String source : scripts) {
            try (var input = new ClassPathResource(source).getInputStream()) {
                var declarations = AUTHORITY_TABLE.matcher(new String(input.readAllBytes(), StandardCharsets.UTF_8));
                while (declarations.find()) names.add(declarations.group(1));
            }
        }
        return names;
    }

    static Set<String> authorityTables() throws IOException {
        Set<String> names = tablesFrom("db/voglander-sqlite.sql",
            "db/migration/sqlite/1.0.21-business-runtime-settings.sql",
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
            "db/migration/sqlite/1.0.55-monitoring.sql");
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
}
