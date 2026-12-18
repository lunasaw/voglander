package io.github.lunasaw.voglander.web.api.vision.plugin;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.*;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.function.BiFunction;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.core.io.ClassPathResource;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.jdbc.core.JdbcTemplate;
import io.github.lunasaw.voglander.manager.manager.VisionPluginVersionManager;
import io.github.lunasaw.voglander.repository.vision.VisionPluginVersionStore;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

class VisionPluginVersionPersistenceTest {
    private static final String ZIP = "a".repeat(64);
    private static final String MANIFEST = "b".repeat(64);
    private static final String PLUGIN = "com.example.counter";
    private static final String VERSION = "1.0.0";
    @TempDir Path home;
    JdbcTemplate jdbc;

    @BeforeEach
    void prepare() {
        var source = new DriverManagerDataSource("jdbc:sqlite:" + home.resolve("versions.db") + "?busy_timeout=5000");
        new ResourceDatabasePopulator(new ClassPathResource("db/migration/sqlite/1.0.25-vision-plugin-registry.sql")).execute(source);
        jdbc = new JdbcTemplate(source);
    }

    @Test
    void siteKeysOrderLimitAndRestartAreStable() {
        var a = registry(jdbc, "a");
        var b = registry(jdbc, "b");
        var first = a.register("request", "bundle", ZIP);
        rejected(404, "未找到插件版本", () -> b.read(PLUGIN, VERSION));
        var other = b.register("request", "bundle", ZIP);
        assertEquals(first, registry(jdbc, "a").register("request", "bundle", ZIP));
        rejected(409, "版本已存在、状态或修订冲突", () -> a.register("request", "changed", ZIP));
        rejected(409, "版本已存在、状态或修订冲突", () -> a.register("another", "bundle", ZIP));
        assertEquals("VERIFIED", a.advanceTrusted(PLUGIN, VERSION, "verified", 0).state());
        assertEquals(other, registry(jdbc, "b").read(PLUGIN, VERSION));
        assertEquals(List.of(other), b.list());

        var store = store(jdbc);
        for (int i = 100; i >= 0; i--) {
            String id = "com.example.p" + (100 + i / 2);
            String version = "1.0." + (i % 2);
            store.insert(new VisionPluginStore.Row("c", id, version, ZIP, MANIFEST, "cpu,gpu", "k" + i, "bundle",
                "UPLOADED", 0, i == 100 ? 2 : 1, null, null));
        }
        var listed = registry(jdbc, "c").list();
        assertEquals(100, listed.size());
        assertEquals("com.example.p150", listed.get(0).pluginId());
        assertEquals("com.example.p100", listed.get(1).pluginId());
        assertEquals("1.0.0", listed.get(1).version());
        assertEquals("1.0.1", listed.get(2).version());
        assertEquals(List.of("cpu", "gpu"), listed.get(2).profiles());
        assertEquals("com.example.p149", listed.get(99).pluginId());
        assertEquals("1.0.0", listed.get(99).version());
    }

    @Test
    void concurrentReplayAndCompetingTransitionsHaveOneWinner() throws Exception {
        var registered = race("INSERT", (service, index) -> service.register("request", "bundle", ZIP));
        assertEquals(registered.get(0), registered.get(1));
        assertEquals(1, registry(jdbc, "a").list().size());
        var attempts = race("UPDATE", (service, index) -> {
            try {
                return service.advanceTrusted(PLUGIN, VERSION, index == 0 ? "verified" : "alternative", 0).state();
            } catch (ResponseStatusException failure) {
                assertEquals(409, failure.getStatusCode().value());
                return failure.getReason();
            }
        });
        assertEquals(List.of("VERIFIED", "版本已存在、状态或修订冲突"), attempts.stream().sorted().toList());
        var current = store(jdbc).find("a", PLUGIN, VERSION);
        assertEquals(1, current.revision());
        assertEquals("VERIFIED", current.state());
        assertTrue(List.of("c".repeat(64), "d".repeat(64)).contains(current.evidenceSha()));
        var replays = race("UPDATE", (service, index) -> service.advanceTrusted(PLUGIN, VERSION, "built", 1));
        assertEquals(replays.get(0), replays.get(1));
        assertEquals(2, registry(jdbc, "a").read(PLUGIN, VERSION).revision());
    }

    @Test
    void lifecycleReadbackRollbackAndStorageFailure() {
        var service = registry(jdbc, "a");
        var failing = registry(new JdbcTemplate(jdbc.getDataSource()) {
            @Override public int update(String sql, Object... args) {
                throw new DataAccessResourceFailureException("write failure");
            }
        }, "a");
        rejected(503, "插件版本存储暂不可用", () -> failing.register("request", "bundle", ZIP));
        assertTrue(service.list().isEmpty());
        var original = service.register("request", "bundle", ZIP);
        rejected(503, "插件版本存储暂不可用", () -> failing.advanceTrusted(PLUGIN, VERSION, "verified", 0));
        assertEquals(original, service.read(PLUGIN, VERSION));
        service.advanceTrusted(PLUGIN, VERSION, "verified", 0);
        service.advanceTrusted(PLUGIN, VERSION, "built", 1);
        var tested = service.advanceTrusted(PLUGIN, VERSION, "tested", 2);
        var before = store(jdbc).find("a", PLUGIN, VERSION);
        assertEquals("cpu=" + "e".repeat(64), before.imageSet());
        var transaction = new TransactionTemplate(new DataSourceTransactionManager(jdbc.getDataSource()));
        transaction.executeWithoutResult(status -> {
            service.approve(PLUGIN, VERSION, 3);
            service.publish(PLUGIN, VERSION, 4);
            assertEquals("PUBLISHED", service.findPublished(PLUGIN, VERSION).state());
            status.setRollbackOnly();
        });
        assertEquals(before, store(jdbc).find("a", PLUGIN, VERSION));
        assertEquals(tested, registry(jdbc, "a").read(PLUGIN, VERSION));
        assertNull(service.findPublished(PLUGIN, VERSION));
        service.approve(PLUGIN, VERSION, 3);
        var published = service.publish(PLUGIN, VERSION, 4);
        assertEquals(published, registry(jdbc, "a").findPublished(PLUGIN, VERSION));
        assertEquals(published, service.publish(PLUGIN, VERSION, 4));
        assertEquals(6, service.revoke(PLUGIN, VERSION, 5).revision());
        assertNull(registry(jdbc, "a").findPublished(PLUGIN, VERSION));
        rejected(409, "版本已存在、状态或修订冲突", () -> service.publish(PLUGIN, VERSION, 4));
        assertEquals("REVOKED", service.read(PLUGIN, VERSION).state());
    }

    private static VisionPluginStore store(JdbcTemplate db) {
        return new VisionPluginStore(new VisionPluginVersionManager(new VisionPluginVersionStore(db)));
    }

    private static VisionPluginRegistry registry(JdbcTemplate db, String site) {
        return new VisionPluginRegistry(store(db),
            (key, ref) -> new VisionPluginRegistry.ImportReceipt(key, PLUGIN, VERSION, ZIP, MANIFEST, List.of("cpu")),
            (key, ref) -> new VisionPluginRegistry.WorkerReceipt(key, PLUGIN, VERSION, ZIP, MANIFEST, switch (ref) {
                case "built" -> "BUILT";
                case "tested" -> "SELF_TESTED";
                default -> "VERIFIED";
            }, (ref.equals("alternative") ? "d" : "c").repeat(64),
                ref.equals("built") || ref.equals("tested") ? Map.of("cpu", "e".repeat(64)) : Map.of()), site);
    }

    private <T> List<T> race(String operation, BiFunction<VisionPluginRegistry, Integer, T> attempt)
        throws Exception {
        var barrier = new CyclicBarrier(2);
        var db = new JdbcTemplate(jdbc.getDataSource()) {
            @Override public int update(String sql, Object... args) {
                if (sql.stripLeading().startsWith(operation)) {
                    try {
                        barrier.await(10, SECONDS);
                    } catch (Exception failure) {
                        throw new AssertionError(failure);
                    }
                }
                return super.update(sql, args);
            }
        };
        var pool = Executors.newFixedThreadPool(2);
        try {
            var first = pool.submit(() -> attempt.apply(registry(db, "a"), 0));
            var second = pool.submit(() -> attempt.apply(registry(db, "a"), 1));
            return List.of(first.get(15, SECONDS), second.get(15, SECONDS));
        } finally {
            pool.shutdownNow();
        }
    }

    private static void rejected(int status, String message, org.junit.jupiter.api.function.Executable action) {
        var failure = assertThrows(ResponseStatusException.class, action);
        assertEquals(status, failure.getStatusCode().value());
        assertEquals(message, failure.getReason());
    }
}
