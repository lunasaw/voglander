package io.github.lunasaw.voglander.service.vision.plugin.events;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.Clock;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.sqlite.SQLiteDataSource;
import org.sqlite.SQLiteConfig;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

final class VisionPluginEventCoreSqliteTest {
    private static final String SITE = "site-A";
    private static final String EXEC = "execution-A";
    private static final long NOW = 1_790_000_000_000L;

    @Test void endToEndTransactionAndFences() throws Exception {
        Path db = Files.createTempFile("vision-events-test-", ".sqlite");
        var source = new SQLiteDataSource();
        source.setUrl("jdbc:sqlite:" + db);
        try {
            try (var c = source.getConnection(); var st = c.createStatement()) {
                String ddl = Files.readString(Path.of("../sql/migration/sqlite/1.0.27-vision-plugin-events.sql"));
                for (int repeat = 0; repeat < 2; repeat++) {
                    for (String sql : ddl.split(";")) {
                        if (!sql.isBlank()) st.execute(sql);
                    }
                }
            }
            var core = new VisionPluginEventCore(source, Clock.fixed(Instant.ofEpochMilli(NOW), ZoneOffset.UTC));
            var a = new VisionPluginEventCore.Binding(SITE, "task-A", EXEC, "person", 1);
            var b = new VisionPluginEventCore.Binding("site-B", "task-B", EXEC, "person", 1);
            core.open(a, NOW + 30_000);
            core.open(b, NOW + 30_000);
            var first = core.append(a, event("a", "person", "0.70", "{\"a\":1,\"b\":2}"));
            assertEquals(first, core.append(a, event("a", "person", "0.7", "{\"b\":2.0,\"a\":1}")));
            assertEquals("EVENT_CONFLICT", assertThrows(VisionPluginEventCore.Rejected.class,
                () -> core.append(a, event("a", "person", "0.8", "{}"))).code());
            assertEquals("BINDING_MISMATCH", assertThrows(VisionPluginEventCore.Rejected.class,
                () -> core.append(a, event("new", "vehicle", "0.8", "{}"))).code());
            assertEquals("EVIDENCE_UNAVAILABLE", assertThrows(VisionPluginEventCore.Rejected.class,
                () -> core.append(a, bytes(new String(event("new", "person", "0.8", "{}"), StandardCharsets.UTF_8)
                    .replace("\"result\":{}", "\"evidenceRef\":\"external\",\"result\":{}")))).code());
            var other = core.append(b, event("a", "person", "0.70", "{}"));
            assertTrue(other.cursor() > first.cursor());
            assertEquals(1, core.readOutbox(SITE, 0, 10).size());
            assertEquals(1, core.readOutbox("site-B", 0, 10).size());

            try (var c = source.getConnection(); var st = c.createStatement()) {
                st.execute("CREATE TRIGGER force_outbox_failure BEFORE INSERT ON tb_vision_plugin_event_outbox BEGIN SELECT raise(ABORT, 'failure'); END");
            }
            assertThrows(java.sql.SQLException.class, () -> core.append(a, event("rollback", "person", "0.7", "{}")));
            try (var c = source.getConnection(); var st = c.createStatement()) {
                st.execute("DROP TRIGGER force_outbox_failure");
            }
            assertEquals(other.cursor() + 1, core.append(a, event("rollback", "person", "0.7", "{}")).cursor());
            var next = new VisionPluginEventCore.Binding(SITE, "task-A", EXEC, "person", 2);
            core.open(next, NOW + 60_000);
            assertEquals("STALE_EXECUTION", assertThrows(VisionPluginEventCore.Rejected.class,
                () -> core.append(a, event("a", "person", "0.70", "{\"a\":1,\"b\":2}"))).code());
            assertEquals(first, core.append(next, event("a", "person", "0.7", "{\"a\":1,\"b\":2}")));
            assertThrows(VisionPluginEventCore.Rejected.class, () -> core.stop(a));
            core.stop(next);
            assertThrows(VisionPluginEventCore.Rejected.class, () -> core.open(next, NOW + 60_000));
            assertThrows(VisionPluginEventCore.Rejected.class, () -> core.append(next, event("c", "person", "0.7", "{}")));
            assertEquals(1, core.readOutbox(SITE, first.cursor(), 10).size());
            var expired = new VisionPluginEventCore(source, Clock.fixed(Instant.ofEpochMilli(NOW + 120_000), ZoneOffset.UTC));
            assertThrows(VisionPluginEventCore.Rejected.class, () -> expired.append(b, event("late", "person", "0.7", "{}")));
            assertEquals(1, core.readOutbox("site-B", 0, 10).size());
        } finally {
            Files.deleteIfExists(db);
        }
    }

    @Test void concurrentWritersSerializeMonotonicOffsetsAndStop() throws Exception {
        Path db = Files.createTempFile("vision-events-concurrent-", ".sqlite");
        var config = new SQLiteConfig();
        config.setBusyTimeout(10_000);
        config.enforceForeignKeys(true);
        var source = new SQLiteDataSource(config);
        source.setUrl("jdbc:sqlite:" + db);
        var pool = Executors.newFixedThreadPool(8);
        try {
            try (var c = source.getConnection(); var st = c.createStatement()) {
                String ddl = Files.readString(Path.of("../sql/migration/sqlite/1.0.27-vision-plugin-events.sql"));
                for (String sql : ddl.split(";")) if (!sql.isBlank()) st.execute(sql);
            }
            var core = new VisionPluginEventCore(source, Clock.fixed(Instant.ofEpochMilli(NOW), ZoneOffset.UTC));
            var a = new VisionPluginEventCore.Binding(SITE, "task-A", EXEC, "person", 1);
            core.open(a, NOW + 30_000);
            var go = new CountDownLatch(1);
            var work = new ArrayList<Future<VisionPluginEventCore.Receipt>>();
            for (int i = 0; i < 32; i++) {
                var id = "event-" + (i % 16);
                work.add(pool.submit(() -> { go.await(); return core.append(a, event(id, "person", "0.7", "{}")); }));
            }
            go.countDown();
            for (int i = 0; i < 16; i++) assertEquals(work.get(i).get(15, TimeUnit.SECONDS), work.get(16 + i).get(15, TimeUnit.SECONDS));
            var accepted = core.readOutbox(SITE, 0, 100);
            assertEquals(16, accepted.size());
            for (int i = 0; i < accepted.size(); i++) assertEquals(i + 1, accepted.get(i).cursor());
            assertEquals(accepted.subList(8, 12), core.readOutbox(SITE, accepted.get(7).cursor(), 4));

            assertEquals("INVALID_EVENT", assertThrows(VisionPluginEventCore.Rejected.class,
                () -> core.append(a, event("duplicate-json", "person", "0.7", "{\"a\":1,\"a\":2}"))).code());
            var stopRace = new CountDownLatch(1);
            var stop = pool.submit(() -> { stopRace.await(); core.stop(a); return true; });
            var append = pool.submit(() -> {
                stopRace.await();
                try { return core.append(a, event("racing", "person", "0.7", "{}")).cursor(); }
                catch (VisionPluginEventCore.Rejected rejected) {
                    assertEquals("STALE_EXECUTION", rejected.code());
                    return 0L;
                }
            });
            stopRace.countDown();
            assertTrue(stop.get(15, TimeUnit.SECONDS));
            long racing = append.get(15, TimeUnit.SECONDS);
            assertEquals(racing == 0 ? 16 : 17, core.readOutbox(SITE, 0, 100).size());
            assertThrows(VisionPluginEventCore.Rejected.class,
                () -> core.append(a, event("after-stop", "person", "0.7", "{}")));
        } finally {
            pool.shutdownNow();
            Files.deleteIfExists(db);
        }
    }

    private static byte[] event(String id, String detector, String confidence, String result) {
        return bytes("""
            {"specversion":"1.0","type":"voglander.vision.detected.v1","time":"2026-11-01T00:00:00Z",
            "source":"urn:voglander:execution:execution-A","id":"%s","data":{"detectionType":"%s","confidence":%s,"result":%s}}
            """.formatted(id, detector, confidence, result));
    }

    private static byte[] bytes(String value) { return value.getBytes(StandardCharsets.UTF_8); }
}
