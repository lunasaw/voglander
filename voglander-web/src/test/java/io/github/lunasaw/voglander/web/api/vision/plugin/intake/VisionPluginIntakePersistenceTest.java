package io.github.lunasaw.voglander.web.api.vision.plugin.intake;

import static io.github.lunasaw.voglander.web.api.vision.plugin.intake.VisionPluginIntakeTest.*;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.*;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.core.io.ClassPathResource;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.jdbc.core.JdbcTemplate;
import io.github.lunasaw.voglander.manager.manager.VisionPluginIntakeManager;
import io.github.lunasaw.voglander.repository.vision.VisionPluginIntakeStore;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.web.server.ResponseStatusException;

class VisionPluginIntakePersistenceTest {
    private static final Clock NOW = Clock.fixed(Instant.ofEpochMilli(1700000000000L), ZoneOffset.UTC);
    @TempDir Path home;
    JdbcTemplate jdbc;

    @BeforeEach
    void prepare() {
        var source = new DriverManagerDataSource("jdbc:sqlite:" + home.resolve("quota.db") + "?busy_timeout=5000");
        new ResourceDatabasePopulator(new ClassPathResource("db/migration/sqlite/1.0.26-vision-plugin-intake.sql")).execute(source);
        jdbc = new JdbcTemplate(source);
    }

    @Test
    void lastSlotHasOneWinnerAndOtherSiteIsIndependent() throws Exception {
        var first = intake(jdbc, "a", null, NOW);
        for (int i = 0; i < 7; i++) upload(first);
        var barrier = new CyclicBarrier(2);
        var contenders = new JdbcTemplate(jdbc.getDataSource()) {
            @Override public int update(String sql, Object... args) {
                if (sql.contains("INSERT") && Integer.valueOf(8).equals(args[1])) await(barrier);
                return super.update(sql, args);
            }
        };
        var outcomes = race(() -> {
            try {
                return upload(intake(contenders, "a", null, NOW)).state();
            } catch (ResponseStatusException failure) {
                assertEquals(429, failure.getStatusCode().value());
                return failure.getReason();
            }
        });
        assertEquals(List.of("QUARANTINED", "站点隔离制品配额已满，需运维清理"), outcomes);
        assertEquals(8, count("a"));
        var other = upload(intake(jdbc, "b", null, NOW));
        assertEquals(1, count("b"));
        rejected(404, "未找到制品票据", () -> first.read(other.ticket()));
    }

    @Test
    void receiptRaceExpiryAndRestartPreserveQuota() throws Exception {
        var key = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        var ticket = upload(intake(jdbc, "a", key, NOW));
        var barrier = new CyclicBarrier(2);
        var contenders = new JdbcTemplate(jdbc.getDataSource()) {
            @Override public int update(String sql, Object... args) {
                if (sql.contains("ACCEPTED")) await(barrier);
                return super.update(sql, args);
            }
        };
        var proof = proof(ticket, MANIFEST, NOW.millis() + 1);
        var signature = sign(proof, key.getPrivate());
        assertEquals(List.of("ACCEPTED", "ACCEPTED"),
            race(() -> intake(contenders, "a", key, NOW).accept(proof, signature).state()));
        var restarted = intake(jdbc, "a", key, NOW);
        assertEquals(MANIFEST, restarted.find("a", ticket.ticket()).manifestSha256());
        var different = proof(ticket, "c".repeat(64), proof.validUntilEpochMs());
        rejected(409, "制品票据状态冲突", () -> restarted.accept(different, sign(different, key.getPrivate())));
        var expired = intake(jdbc, "a", key, Clock.fixed(Instant.ofEpochMilli(proof.validUntilEpochMs()), ZoneOffset.UTC));
        assertNull(expired.find("a", ticket.ticket()));
        rejected(400, "校验证明不满足首期兼容契约或已过期", () -> expired.accept(proof, signature));
        assertEquals("ACCEPTED", expired.read(ticket.ticket()).state());
        assertEquals(1, count("a"));
    }

    @Test
    void interruptedBodyAndFailedQuarantineCompensateOnlyReceiving() throws Exception {
        var service = intake(jdbc, "a", null, NOW);
        String unavailable = "可信制品接收暂不可用";
        rejected(503, unavailable, () -> service.stage(1, new InputStream() {
            @Override public int read() throws IOException {
                assertEquals("RECEIVING", jdbc.queryForObject("SELECT intake_state FROM tb_vision_plugin_intake", String.class));
                throw new IOException("interrupted");
            }
        }));
        assertEquals(0, count("a"));
        var failure = new JdbcTemplate(jdbc.getDataSource()) {
            @Override public int update(String sql, Object... args) {
                if (sql.contains("QUARANTINED")) throw new DataAccessResourceFailureException("write failed");
                return super.update(sql, args);
            }
        };
        rejected(503, unavailable, () -> upload(intake(failure, "a", null, NOW)));
        assertEquals(0, count("a"));
        var changed = new JdbcTemplate(jdbc.getDataSource()) {
            @Override public int update(String sql, Object... args) {
                if (sql.contains("QUARANTINED")) {
                    assertEquals(1, jdbc.update("UPDATE tb_vision_plugin_intake SET intake_state='QUARANTINED' WHERE site_key=?", "a"));
                }
                return super.update(sql, args);
            }
        };
        rejected(503, unavailable, () -> upload(intake(changed, "a", null, NOW)));
        assertEquals(1, count("a"));
        try (var files = Files.list(home.resolve("private/a"))) {
            assertEquals(0, files.count());
        }
        assertEquals("QUARANTINED", upload(service).state());
        assertEquals(2, count("a"));
    }

    @Test
    void switchesAndPrivateDirectoryGateIntake() {
        var runner = new ApplicationContextRunner().withBean(JdbcTemplate.class, () -> jdbc)
            .withUserConfiguration(VisionPluginIntake.class, VisionPluginIntakeManager.class, VisionPluginIntakeStore.class);
        String plugin = "voglander.vision-plugins.enabled=true";
        String enabled = "voglander.vision-plugins.intake.enabled=true";
        for (var off : List.of(runner, runner.withPropertyValues(plugin), runner.withPropertyValues(enabled))) {
            off.run(context -> assertTrue(context.getBeansOfType(VisionPluginIntake.class).isEmpty()));
        }
        runner.withPropertyValues(plugin, enabled).run(context ->
            rejected(503, "可信制品接收暂不可用", () -> upload(context.getBean(VisionPluginIntake.class))));
        runner.withPropertyValues(plugin, enabled, "voglander.vision-plugins.intake.private-directory=" + home.resolve("on"))
            .run(context -> assertEquals("QUARANTINED", upload(context.getBean(VisionPluginIntake.class)).state()));
    }

    private VisionPluginIntake intake(JdbcTemplate db, String site, KeyPair key, Clock clock) {
        return new VisionPluginIntake(new VisionPluginIntakeManager(new VisionPluginIntakeStore(db)),
            home.resolve("private"), site, VALIDATOR, key == null ? null : key.getPublic(), clock);
    }

    private static VisionPluginIntake.Ticket upload(VisionPluginIntake intake) {
        return intake.stage(ZIP.length, new ByteArrayInputStream(ZIP));
    }

    private static VisionPluginIntake.ValidationReceipt proof(VisionPluginIntake.Ticket ticket, String manifest, long until) {
        return new VisionPluginIntake.ValidationReceipt("a", ticket.ticket(), ticket.zipSha256(), manifest,
            "com.example.counter", "1.0.0", List.of("cpu"), VALIDATOR, until);
    }

    private int count(String site) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM tb_vision_plugin_intake WHERE site_key=?", Integer.class, site);
    }

    private static void rejected(int status, String message, org.junit.jupiter.api.function.Executable action) {
        var failure = assertThrows(ResponseStatusException.class, action);
        assertEquals(status, failure.getStatusCode().value());
        assertEquals(message, failure.getReason());
    }

    private static void await(CyclicBarrier barrier) {
        try {
            barrier.await(10, SECONDS);
        } catch (Exception failure) {
            throw new AssertionError(failure);
        }
    }

    private static List<String> race(Callable<String> attempt) throws Exception {
        var pool = Executors.newFixedThreadPool(2);
        try {
            var one = pool.submit(attempt);
            var two = pool.submit(attempt);
            return java.util.stream.Stream.of(one.get(15, SECONDS), two.get(15, SECONDS)).sorted().toList();
        } finally {
            pool.shutdownNow();
        }
    }
}
