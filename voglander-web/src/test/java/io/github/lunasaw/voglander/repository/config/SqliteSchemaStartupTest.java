package io.github.lunasaw.voglander.repository.config;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import javax.sql.DataSource;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabaseBuilder;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabaseType;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.lunasaw.voglander.manager.cluster.RegionalMediaStore;
import io.github.lunasaw.voglander.repository.cluster.RegionalMediaRepository;

class SqliteSchemaStartupTest {

    private static final String SCHEMA_INIT_ENABLED = "voglander.sqlite.schema-init.enabled";
    private static final String CATALOG = "SELECT type, name, tbl_name, sql FROM sqlite_schema ORDER BY type, name";
    private static final Set<String> FEATURE_TABLES = Set.of(
        "tb_vision_task_batch", "tb_vision_plugin_version", "tb_vision_plugin_intake", "ty_event",
        "tb_regional_media_policy");
    private static final String INITIAL_ADMIN = "SELECT username FROM tb_user WHERE id = 1";
    private static final List<Class<?>> STARTUP_WRITERS = List.of(
        SqlitePragmaConfig.class, RegionalMediaStore.class, SqliteRegionalMediaSchemaMigrator.class,
        SqliteVisionSchemaMigrator.class,
        SqliteVisionPluginSchemaMigrator.class, SqliteVisionPluginIntakeSchemaMigrator.class,
        SqliteTianyanSchemaMigrator.class);

    @TempDir
    Path directory;

    @Test
    void initializesEmptyDatabaseWithFeatureMigratorsRegisteredFirst() {
        DataSource dataSource = sqliteDataSource();
        startup(dataSource).run(context -> {
            assertNull(context.getStartupFailure());
            assertNotNull(context.getBean(SqliteSchemaInitializer.class));

            JdbcTemplate jdbc = new JdbcTemplate(dataSource);
            assertEquals("admin", jdbc.queryForObject(INITIAL_ADMIN, String.class));
            assertTrue(sqliteTableNames(jdbc).containsAll(FEATURE_TABLES));
            assertTrue(sqliteTableNames(jdbc).contains("tb_cascade_channel"));
            assertTrue(sqliteTableNames(jdbc).contains("tb_iptv_channel"));
            assertEquals(0, jdbc.queryForObject("SELECT count(*) FROM tb_iptv_sync_log", Integer.class));
            assertEquals("wal", jdbc.queryForObject("PRAGMA journal_mode", String.class));
        });
    }

    @Test
    void rejectsDamagedDatabaseBeforeFeatureMigratorsWrite() {
        DataSource dataSource = sqliteDataSource();
        JdbcTemplate jdbc = new JdbcTemplate(dataSource);
        jdbc.execute("CREATE TABLE tb_user (id INTEGER PRIMARY KEY, username TEXT NOT NULL)");
        jdbc.update("INSERT INTO tb_user (id, username) VALUES (42, 'retained-user')");
        var schemaBefore = jdbc.queryForList(CATALOG);
        var usersBefore = jdbc.queryForList("SELECT id, username FROM tb_user ORDER BY id");

        for (Class<?> firstWriter : STARTUP_WRITERS) {
            List<Class<?>> startupOrder = new ArrayList<>(STARTUP_WRITERS);
            startupOrder.remove(firstWriter);
            startupOrder.add(0, firstWriter);
            startup(dataSource, startupOrder)
                .withPropertyValues(SCHEMA_INIT_ENABLED + "=true")
                .run(context -> assertAll(firstWriter.getSimpleName(),
                    () -> assertNotNull(context.getStartupFailure(), "残缺库应阻断启动"),
                    () -> assertEquals(schemaBefore, jdbc.queryForList(CATALOG), "拒启前不得写入迁移对象"),
                    () -> assertEquals(usersBefore, jdbc.queryForList("SELECT id, username FROM tb_user ORDER BY id")),
                    () -> assertEquals("delete", jdbc.queryForObject("PRAGMA journal_mode", String.class))));
        }
    }

    @Test
    void keepsRegionalPolicyAuditAndLeaseAcrossRestart() {
        DataSource dataSource = sqliteDataSource();
        JdbcTemplate jdbc = new JdbcTemplate(dataSource);
        startup(dataSource).run(context -> {
            assertNull(context.getStartupFailure());
            var store = context.getBean(RegionalMediaStore.class);
            var initial = store.read().orElseThrow();
            assertEquals(0, initial.revision());
            store.replace(initial, "original");
            jdbc.update("INSERT INTO tb_regional_media_lease "
                + "(lease_id,device_id,node_id,region,operation,reason,created_at,releasable_before) VALUES (?,?,?,?,?,?,?,?)",
                "history", "cam", "east", "beijing", "ONVIF_PULL", "LOCAL", 37L, 0L);
        });
        var policy = jdbc.queryForList("SELECT * FROM tb_regional_media_policy");
        var audit = jdbc.queryForList("SELECT * FROM tb_regional_media_audit");
        var leases = jdbc.queryForList("SELECT * FROM tb_regional_media_lease");
        startup(dataSource).run(context -> {
            assertNull(context.getStartupFailure());
            var store = context.getBean(RegionalMediaStore.class);
            assertEquals(1, store.read().orElseThrow().revision());
            assertEquals("original", store.audit(1).get(0).operator());
            assertEquals("history", store.allocations(1).get(0).leaseId());
            assertEquals(policy, jdbc.queryForList("SELECT * FROM tb_regional_media_policy"));
            assertEquals(audit, jdbc.queryForList("SELECT * FROM tb_regional_media_audit"));
            assertEquals(leases, jdbc.queryForList("SELECT * FROM tb_regional_media_lease"));
        });
    }

    @Test
    void explicitlyEnablesBaseSchemaInitialization() {
        DataSource dataSource = sqliteDataSource();
        startup(dataSource)
            .withPropertyValues(SCHEMA_INIT_ENABLED + "=true")
            .run(context -> {
                assertNull(context.getStartupFailure());
                assertNotNull(context.getBean(SqliteSchemaInitializer.class));
                assertEquals("admin", new JdbcTemplate(dataSource).queryForObject(INITIAL_ADMIN, String.class));
            });
    }

    @Test
    void disabledBaseInitializerKeepsIndependentFeatureMigrations() {
        assertBaseInitializerInactive("false");
    }

    @Test
    void invalidBaseInitializerPropertyKeepsIndependentFeatureMigrations() {
        assertBaseInitializerInactive("invalid");
    }

    @Test
    void skipsNonSqliteDataSource() {
        var database = new EmbeddedDatabaseBuilder()
            .generateUniqueName(true)
            .setType(EmbeddedDatabaseType.H2)
            .build();
        try {
            startup(database).run(context -> {
                assertNull(context.getStartupFailure());
                assertNotNull(context.getBean(SqliteSchemaInitializer.class));
                assertEquals(0, new JdbcTemplate(database).queryForObject(
                    "SELECT count(*) FROM information_schema.tables WHERE table_schema = 'PUBLIC'", Integer.class));
            });
        } finally {
            database.shutdown();
        }
    }

    @Test
    void baseInitializerStartsWithoutDataSource() {
        new ApplicationContextRunner()
            .withUserConfiguration(SqliteSchemaInitializer.class)
            .run(context -> {
                assertNull(context.getStartupFailure());
                assertNotNull(context.getBean(SqliteSchemaInitializer.class));
                assertTrue(context.getBeansOfType(DataSource.class).isEmpty());
            });
    }

    private void assertBaseInitializerInactive(String propertyValue) {
        DataSource dataSource = sqliteDataSource();
        startup(dataSource)
            .withPropertyValues(SCHEMA_INIT_ENABLED + "=" + propertyValue)
            .run(context -> {
                assertNull(context.getStartupFailure());
                assertTrue(context.getBeansOfType(SqliteSchemaInitializer.class).isEmpty());

                List<String> tables = sqliteTableNames(new JdbcTemplate(dataSource));
                assertTrue(tables.containsAll(FEATURE_TABLES));
                assertFalse(tables.contains("tb_user"));
                assertFalse(tables.contains("tb_cascade_channel"));
            });
    }

    private DataSource sqliteDataSource() {
        DriverManagerDataSource dataSource = new DriverManagerDataSource();
        dataSource.setDriverClassName("org.sqlite.JDBC");
        dataSource.setUrl("jdbc:sqlite:" + directory.resolve("startup.db"));
        return dataSource;
    }

    private static List<String> sqliteTableNames(JdbcTemplate jdbc) {
        return jdbc.queryForList("SELECT name FROM sqlite_schema WHERE type = 'table'", String.class);
    }

    private static ApplicationContextRunner startup(DataSource dataSource) {
        return startup(dataSource, STARTUP_WRITERS);
    }

    private static ApplicationContextRunner startup(DataSource dataSource, List<Class<?>> startupOrder) {
        return new ApplicationContextRunner()
            .withBean(DataSource.class, () -> dataSource)
            .withBean(JdbcTemplate.class, () -> new JdbcTemplate(dataSource))
            .withBean(ObjectMapper.class, ObjectMapper::new)
            .withPropertyValues(
                "voglander.vision.enabled=true",
                "voglander.vision-plugins.enabled=true",
                "voglander.vision-plugins.intake.enabled=true",
                "voglander.tianyan.enabled=true")
            .withUserConfiguration(startupOrder.toArray(Class<?>[]::new))
            .withUserConfiguration(RegionalMediaRepository.class, SqliteSchemaInitializer.class);
    }
}
