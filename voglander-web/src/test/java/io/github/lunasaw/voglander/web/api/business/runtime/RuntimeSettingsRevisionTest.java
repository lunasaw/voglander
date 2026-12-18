package io.github.lunasaw.voglander.web.api.business.runtime;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.file.Path;
import java.util.Optional;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import javax.sql.DataSource;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.UncategorizedSQLException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.web.server.ResponseStatusException;

import io.github.lunasaw.voglander.manager.manager.RuntimeSettingsManager;
import io.github.lunasaw.voglander.manager.manager.RuntimeSettingsManager.Definition;
import io.github.lunasaw.voglander.manager.manager.RuntimeSettingsManager.Value;
import io.github.lunasaw.voglander.repository.runtime.RuntimeSettingsStore;

class RuntimeSettingsRevisionTest {
    @TempDir Path home;

    @Test
    void competingWritesPreserveVersionTimeAndIndependentKeys() throws Exception {
        var source = new DriverManagerDataSource("jdbc:sqlite:" + home.resolve("runtime.db") + "?busy_timeout=5000");
        new ResourceDatabasePopulator(new ClassPathResource("db/migration/sqlite/1.0.21-business-runtime-settings.sql"))
            .execute(source);
        verifySettings(source);
    }

    void verifySettings(DataSource source) throws Exception {
        var key = Definition.PYTHON_PLUGIN_MANAGEMENT_ENABLED;
        var protocol = Definition.PROTOCOL_LAB_ENABLED;
        var jdbc = new JdbcTemplate(source);
        assertTrue(settings(source).read(key).isEmpty());
        assertFalse(new PythonPluginManagementSettings(settings(source), false).read().value());
        assertTrue(new PythonPluginManagementSettings(settings(source), true).read().value());
        var other = settings(source).compareAndSet(protocol, true, 0).orElseThrow();
        assertEquals(1, other.version());
        for (long expected = 0; expected < 2; expected++) {
            var winner = race(source, key, expected);
            assertEquals(expected + 1, winner.version());
            assertEquals(winner, settings(source).read(key).orElseThrow());
            assertEquals(winner.updatedAt().toEpochMilli(), jdbc.queryForObject(
                "SELECT updated_epoch_ms FROM tb_business_setting_kv WHERE setting_key = ?",
                Long.class, "pythonPluginManagementEnabled"));
            var plugin = new PythonPluginManagementSettings(settings(source), !winner.enabled());
            var before = plugin.read();
            assertEquals(winner.enabled(), before.value());
            assertEquals(winner.updatedAt(), before.updatedAt());
            assertEquals(before, plugin.update(winner.enabled(), winner.version()));
            long stale = expected;
            assertEquals(409, assertThrows(ResponseStatusException.class,
                () -> plugin.update(!winner.enabled(), stale)).getStatusCode().value());
            assertEquals(winner, settings(source).read(key).orElseThrow());
            assertEquals(other, settings(source).read(protocol).orElseThrow());
        }
        var current = settings(source).read(key);
        try (var connection = source.getConnection()) {
            if ("SQLite".equals(connection.getMetaData().getDatabaseProductName())) {
                assertThrows(UncategorizedSQLException.class, () -> settings(source).compareAndSet(key, false, 0));
            } else {
                assertTrue(settings(source).compareAndSet(key, false, 0).isEmpty());
            }
        }
        for (long invalid : new long[]{-1, Long.MAX_VALUE}) {
            assertThrows(IllegalArgumentException.class, () -> settings(source).compareAndSet(key, false, invalid));
        }
        assertTrue(settings(source).compareAndSet(key, false, 1).isEmpty());
        assertEquals(current, settings(source).read(key));
        assertEquals(1, jdbc.update("UPDATE tb_business_setting_kv SET revision = ? WHERE setting_key = ?",
            Long.MAX_VALUE - 1, "protocolLabEnabled"));
        var last = settings(source).compareAndSet(protocol, false, Long.MAX_VALUE - 1).orElseThrow();
        assertEquals(Long.MAX_VALUE, last.version());
        assertEquals(last, settings(source).read(protocol).orElseThrow());
        assertEquals(current, settings(source).read(key));
    }

    private Value race(DataSource source, Definition key, long version) throws Exception {
        var gate = new CyclicBarrier(2);
        var pool = Executors.newFixedThreadPool(2);
        try {
            var a = pool.submit(() -> attempt(source, key, true, version, gate));
            var b = pool.submit(() -> attempt(source, key, false, version, gate));
            var first = a.get(15, TimeUnit.SECONDS);
            var second = b.get(15, TimeUnit.SECONDS);
            assertNotEquals(first.isPresent(), second.isPresent());
            var winner = first.or(() -> second).orElseThrow();
            assertEquals(first.isPresent(), winner.enabled());
            return winner;
        } finally {
            pool.shutdownNow();
        }
    }

    private Optional<Value> attempt(DataSource source, Definition key, boolean enabled, long version, CyclicBarrier gate)
        throws Exception {
        var settings = settings(source);
        gate.await(10, TimeUnit.SECONDS);
        // SQLite's driver reports a competing first insert as an uncategorized primary-key error.
        // The Web adapter historically maps this exact failure to 503, unlike a stale revision (409).
        try {
            return settings.compareAndSet(key, enabled, version);
        } catch (UncategorizedSQLException duplicate) {
            assertEquals(0, version);
            assertInstanceOf(org.sqlite.SQLiteException.class, duplicate.getSQLException());
            assertTrue(duplicate.getSQLException().getMessage().contains("SQLITE_CONSTRAINT_PRIMARYKEY"));
            assertTrue(duplicate.getSQLException().getMessage().contains("tb_business_setting_kv.setting_key"));
            var staleReader = org.mockito.Mockito.spy(settings(source));
            org.mockito.Mockito.doReturn(Optional.empty()).when(staleReader).read(key);
            var plugin = new PythonPluginManagementSettings(staleReader, false);
            assertEquals(503, assertThrows(ResponseStatusException.class, () -> plugin.update(enabled, 0))
                .getStatusCode().value());
            return Optional.empty();
        }
    }

    private RuntimeSettingsManager settings(DataSource source) {
        return new RuntimeSettingsManager(new RuntimeSettingsStore(new JdbcTemplate(source)));
    }
}
