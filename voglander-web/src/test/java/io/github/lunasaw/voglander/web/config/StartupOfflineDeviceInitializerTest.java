package io.github.lunasaw.voglander.web.config;

import static org.junit.jupiter.api.Assertions.*;

import io.github.lunasaw.voglander.manager.manager.StartupOfflineDeviceManager;
import io.github.lunasaw.voglander.repository.bootstrap.StartupOfflineDeviceStore;
import io.github.lunasaw.voglander.repository.config.SqliteSchemaInitializer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import javax.sql.DataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.core.io.ClassPathResource;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.transaction.support.TransactionTemplate;

public class StartupOfflineDeviceInitializerTest {
    private static final String SWITCH = "voglander.bootstrap.offline-device-examples=";
    @TempDir Path directory;
    private Path database;
    private JdbcTemplate db;

    @BeforeEach
    void prepare() {
        database = directory.resolve("examples.db");
        var source = new DriverManagerDataSource("jdbc:sqlite:" + database + "?busy_timeout=10000");
        new ResourceDatabasePopulator(new ClassPathResource("db/voglander-sqlite.sql"),
            new ClassPathResource("db/migration/sqlite/1.0.12-onvif-devices.sql"),
            new ClassPathResource("db/migration/sqlite/1.0.21-business-runtime-settings.sql")).execute(source);
        db = new JdbcTemplate(source);
    }

    private ApplicationContextRunner context() {
        return new ApplicationContextRunner()
            .withBean(DataSource.class, db::getDataSource)
            .withBean(JdbcTemplate.class, () -> db)
            .withBean(DataSourceTransactionManager.class, () -> new DataSourceTransactionManager(db.getDataSource()))
            .withUserConfiguration(StartupOfflineDeviceStore.class, StartupOfflineDeviceManager.class,
                StartupOfflineDeviceInitializer.class);
    }

    @Test
    void onlyExplicitTrueSeedsAfterReady() throws Exception {
        var before = Files.readAllBytes(database);
        for (var runner : List.of(context(), context().withPropertyValues(SWITCH + "false"),
                context().withPropertyValues(SWITCH + "invalid"))) {
            runner.run(ctx -> {
                assertTrue(ctx.getBeansOfType(StartupOfflineDeviceInitializer.class).isEmpty());
                ctx.publishEvent(new ApplicationReadyEvent(new SpringApplication(getClass()), new String[0],
                    ctx.getSourceApplicationContext(), Duration.ZERO));
                assertArrayEquals(before, Files.readAllBytes(database));
            });
        }
        context().withPropertyValues(SWITCH + "true").run(ctx -> {
            assertNotNull(ctx.getBean(StartupOfflineDeviceInitializer.class));
            counts(0, 0, 0);
            ctx.publishEvent(new ApplicationReadyEvent(new SpringApplication(getClass()), new String[0],
                ctx.getSourceApplicationContext(), Duration.ZERO));
            counts(2, 6, 6);
        });
    }

    @Test
    void damagedSchemaPreventsReadyWithoutWriting() throws Exception {
        db.execute("DROP TABLE tb_device_channel");
        var before = Files.readAllBytes(database);
        context().withPropertyValues(SWITCH + "true", "voglander.sqlite.schema-init.enabled=true")
            .withUserConfiguration(SqliteSchemaInitializer.class).run(ctx -> {
                assertNotNull(ctx.getStartupFailure());
                assertTrue(ctx.getStartupFailure().getMessage().contains("sqliteSchemaInitializer"));
            });
        assertArrayEquals(before, Files.readAllBytes(database));
    }

    @Test
    void failuresRollbackOnlyTheirStageAndResumeAfterRestart() {
        db.execute("""
            CREATE TRIGGER fail_registry BEFORE INSERT ON tb_onvif_device
            BEGIN SELECT RAISE(ABORT,'registry failure'); END
            """);
        assertThrows(DataAccessException.class, () -> initializer(db).seed());
        counts(0, 0, 0);
        assertEquals(0, count("SELECT COUNT(*) FROM tb_device_channel"));
        db.execute("DROP TRIGGER fail_registry");
        db.execute("""
            CREATE TRIGGER fail_location BEFORE INSERT ON tb_device_position
            WHEN (SELECT COUNT(*) FROM tb_device_position) > 0
            BEGIN SELECT RAISE(ABORT,'position failure'); END
            """);
        assertThrows(DataAccessException.class, () -> initializer(db).seed());
        counts(1, 6, 0);
        assertEquals("bootstrap.startupDeviceExamples.v1",
            db.queryForObject("SELECT setting_key FROM tb_business_setting_kv", String.class));
        db.execute("DROP TRIGGER fail_location");
        initializer(db).seed();
        counts(2, 6, 6);
        assertEquals(1, count("SELECT COUNT(*) FROM tb_business_setting_kv WHERE setting_key='bootstrap.startupDeviceExampleLocations.v1'"));
    }

    @Test
    void sameIdWithoutExampleHistoryRemainsUntouched() {
        var gb = StartupOfflineDeviceExamples.GB.get(0);
        var onvif = StartupOfflineDeviceExamples.ONVIF.get(0);
        for (var row : List.of(gb, onvif)) {
            db.update("""
                INSERT INTO tb_device (device_id, type, status, name, ip, port, server_ip)
                VALUES (?, 9, 0, 'operator', '127.0.0.1', 1, 'local')
                """, row.deviceId());
        }
        initializer(db).seed();
        counts(2, 6, 4);
        assertEquals(2, count("SELECT COUNT(*) FROM tb_device WHERE type=9 AND name='operator'"));
        assertEquals(0, count("SELECT COUNT(*) FROM tb_device_channel WHERE device_id=?", gb.deviceId()));
        assertEquals(0, count("SELECT COUNT(*) FROM tb_onvif_device WHERE id=?", onvif.registryId()));
    }

    @Test
    void realOfflineDeviceWithReservedIdAndNoHistoryDoesNotReceiveAPosition() {
        var gb = StartupOfflineDeviceExamples.GB.get(0);
        db.update("""
            INSERT INTO tb_device (device_id, type, status, name, ip, port, server_ip, extend)
            VALUES (?, ?, 0, 'operator', '127.0.0.1', 1, 'local', 'legacy metadata')
            """, gb.deviceId(), StartupOfflineDeviceExamples.GB_TYPE);
        initializer(db).seed();
        counts(2, 4, 3);
        assertEquals(0, count("SELECT COUNT(*) FROM tb_device_position WHERE device_id=?", gb.deviceId()));
        assertEquals(1, count("SELECT COUNT(*) FROM tb_device WHERE device_id=? AND extend='legacy metadata'", gb.deviceId()));
    }

    @Test
    void failedMarkerCannotStartInventoryOrSuppressTheError() {
        db.execute("""
            CREATE TRIGGER fail_marker BEFORE INSERT ON tb_business_setting_kv
            BEGIN SELECT RAISE(ABORT,'marker failure'); END
            """);
        assertThrows(DataAccessException.class, () -> initializer(db).seed());
        counts(0, 0, 0);
        db.execute("DROP TRIGGER fail_marker");
        initializer(db).seed();
        counts(2, 6, 6);
    }

    @Test
    void concurrentInitializersCommitOneInventoryAndOneLocationSet() throws Exception {
        var barrier = new CyclicBarrier(4);
        var threads = Executors.newFixedThreadPool(4);
        try {
            var futures = java.util.stream.IntStream.range(0, 4).mapToObj(i -> threads.submit(() -> {
                var worker = initializer(db);
                barrier.await(10, TimeUnit.SECONDS);
                worker.seed();
                return true;
            })).toList();
            for (var result : futures) assertTrue(result.get(30, TimeUnit.SECONDS));
        } finally {
            threads.shutdownNow();
            assertTrue(threads.awaitTermination(10, TimeUnit.SECONDS));
        }
        counts(2, 6, 6);
        assertEquals(6, count("SELECT COUNT(DISTINCT device_id) FROM tb_device_position"));
        assertEquals(3, count("SELECT COUNT(*) FROM tb_onvif_device"));
        assertEquals(3, count("SELECT COUNT(*) FROM tb_device_channel"));
        assertEquals(1, count("SELECT COUNT(*) FROM tb_cascade_platform"));
    }

    @Test
    void bothStagesJoinExistingTransaction() {
        new TransactionTemplate(new DataSourceTransactionManager(db.getDataSource())).executeWithoutResult(status -> {
            initializer(db).seed();
            counts(2, 6, 6);
            status.setRollbackOnly();
        });
        counts(0, 0, 0);
    }

    public static StartupOfflineDeviceInitializer initializer(JdbcTemplate db) {
        return new StartupOfflineDeviceInitializer(new StartupOfflineDeviceManager(
            new StartupOfflineDeviceStore(db), new DataSourceTransactionManager(db.getDataSource())));
    }

    private void counts(int markers, int devices, int positions) {
        assertEquals(markers, count("SELECT COUNT(*) FROM tb_business_setting_kv"));
        assertEquals(devices, count("SELECT COUNT(*) FROM tb_device"));
        assertEquals(positions, count("SELECT COUNT(*) FROM tb_device_position"));
    }

    private int count(String sql, Object... args) {
        return db.queryForObject(sql, Integer.class, args);
    }
}
