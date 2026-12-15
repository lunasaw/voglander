package io.github.lunasaw.voglander.web.api.onvif;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.core.io.ClassPathResource;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.web.server.ResponseStatusException;
import org.sqlite.SQLiteDataSource;

import io.github.lunasaw.voglander.manager.manager.OnvifNetworkSettingsManager;
import io.github.lunasaw.voglander.repository.onvif.OnvifNetworkSettingsStore;

class OnvifNetworkRevisionTest {
    private static final String DEPLOYMENT_SUBNET = "192.168.55.0/24";
    private static final Change FIRST = new Change(List.of("192.168.55.1/32"), true);
    private static final Change SECOND = new Change(List.of("192.168.55.2/32"), false);
    private static final String CONFLICT_REASON = "ONVIF 网络设置已变更，请刷新";
    private static final String UNAVAILABLE_REASON = "ONVIF 网络设置暂不可用";

    @TempDir
    Path directory;

    private JdbcTemplate jdbc;

    @BeforeEach
    void createPolicyTable() {
        var source = newDataSource();
        new ResourceDatabasePopulator(
            new ClassPathResource("db/migration/sqlite/1.0.24-onvif-network-settings.sql")).execute(source);
        jdbc = new JdbcTemplate(source);
    }

    @Test
    void independentFirstWritersPersistOnlyWinningPolicy() throws Exception {
        var defaults = newSettings().read();
        assertEquals(0L, defaults.version());
        assertEquals(0, policyRows());

        var winner = race(0);

        assertEquals(1L, winner.version());
        assertPersisted(winner);
    }

    @Test
    void independentSameVersionWritersAdvanceVersionOnlyOnce() throws Exception {
        var initial = newSettings().save(List.of(), false, 0);
        assertEquals(1L, initial.version());

        var winner = race(initial.version());
        assertEquals(2L, winner.version());

        assertStatus(HttpStatus.CONFLICT, CONFLICT_REASON,
            () -> newSettings().save(List.of("192.168.55.3/32"), true, initial.version()));
        assertPersisted(winner);
    }

    @Test
    void corruptStoredPolicyFailsClosedInsteadOfUsingDeploymentDefault() {
        newSettings().save(FIRST.ranges(), FIRST.discovery(), 0);
        assertEquals(1, jdbc.update("""
            UPDATE tb_onvif_network_setting SET allowed_subnets = ? WHERE id = 1
            """, "192.168.55.invalid/32"));

        var restarted = newSettings();
        assertStatus(HttpStatus.SERVICE_UNAVAILABLE, UNAVAILABLE_REASON, restarted::read);
        assertStatus(HttpStatus.SERVICE_UNAVAILABLE, UNAVAILABLE_REASON, () -> new OnvifNetwork(restarted).canDiscover());
        assertEquals(1, policyRows());
    }

    @Test
    void failedFirstWriteReturnsUnavailableAndDoesNotCreatePolicy() {
        jdbc.execute("""
            CREATE TRIGGER reject_policy_insert BEFORE INSERT ON tb_onvif_network_setting
            BEGIN
              SELECT RAISE(ABORT, 'fixture rejected insert');
            END
            """);
        var defaults = newSettings().read();

        assertStatus(HttpStatus.SERVICE_UNAVAILABLE, UNAVAILABLE_REASON,
            () -> newSettings().save(FIRST.ranges(), FIRST.discovery(), 0));

        assertEquals(0, policyRows());
        assertEquals(defaults, newSettings().read());
        assertTrue(defaults.usingDeploymentDefaults());
        assertEquals(List.of(DEPLOYMENT_SUBNET), defaults.allowedSubnets());
        assertTrue(defaults.discoveryEnabled());
    }

    @Test
    void failedUpdateReturnsUnavailableAndPreservesPolicyOnRestart() {
        var original = newSettings().save(FIRST.ranges(), FIRST.discovery(), 0);
        jdbc.execute("""
            CREATE TRIGGER reject_policy_update BEFORE UPDATE ON tb_onvif_network_setting
            BEGIN
              SELECT RAISE(ABORT, 'fixture rejected update');
            END
            """);

        assertStatus(HttpStatus.SERVICE_UNAVAILABLE, UNAVAILABLE_REASON,
            () -> newSettings().save(SECOND.ranges(), SECOND.discovery(), original.version()));

        assertPersisted(original);
    }

    private OnvifNetworkSettings.Policy race(long version) throws Exception {
        var firstWriter = newSettings();
        var secondWriter = newSettings();
        var start = new CyclicBarrier(2);
        var executor = Executors.newFixedThreadPool(2);
        try {
            var first = executor.submit(() -> attempt(firstWriter, FIRST, version, start));
            var second = executor.submit(() -> attempt(secondWriter, SECOND, version, start));
            var outcomes = List.of(first.get(10, SECONDS), second.get(10, SECONDS));

            var winners = outcomes.stream().filter(outcome -> outcome.saved() != null).toList();
            var losers = outcomes.stream().filter(outcome -> outcome.rejection() != null).toList();
            assertEquals(1, winners.size(), outcomes.toString());
            assertEquals(1, losers.size(), outcomes.toString());
            var winner = winners.get(0);
            var rejection = losers.get(0).rejection();
            assertEquals(HttpStatus.CONFLICT, rejection.getStatusCode());
            assertEquals(CONFLICT_REASON, rejection.getReason());
            assertEquals(winner.proposed().ranges(), winner.saved().allowedSubnets());
            assertEquals(winner.proposed().discovery(), winner.saved().discoveryEnabled());
            return winner.saved();
        } finally {
            executor.shutdownNow();
            assertTrue(executor.awaitTermination(5, SECONDS), "concurrent writers must terminate");
        }
    }

    private static Attempt attempt(OnvifNetworkSettings writer, Change change, long version, CyclicBarrier start)
        throws Exception {
        start.await(5, SECONDS);
        try {
            return new Attempt(change, writer.save(change.ranges(), change.discovery(), version), null);
        } catch (ResponseStatusException rejection) {
            return new Attempt(change, null, rejection);
        }
    }

    private void assertPersisted(OnvifNetworkSettings.Policy expected) {
        assertEquals(1, policyRows());
        assertNotNull(expected.updatedAt());
        assertFalse(expected.usingDeploymentDefaults());
        assertTrue(expected.limitToDeploymentSubnets());
        assertEquals(expected, newSettings().read());
    }

    private int policyRows() {
        return jdbc.queryForObject("SELECT count(*) FROM tb_onvif_network_setting", Integer.class);
    }

    private OnvifNetworkSettings newSettings() {
        var store = new OnvifNetworkSettingsStore(new JdbcTemplate(newDataSource()));
        return new OnvifNetworkSettings(new OnvifNetworkSettingsManager(store), DEPLOYMENT_SUBNET, true);
    }

    private SQLiteDataSource newDataSource() {
        var source = new SQLiteDataSource();
        source.setUrl("jdbc:sqlite:" + directory.resolve("revision.db") + "?busy_timeout=5000");
        return source;
    }

    private static void assertStatus(HttpStatus expectedStatus, String expectedReason, Executable operation) {
        var error = assertThrows(ResponseStatusException.class, operation);
        assertEquals(expectedStatus, error.getStatusCode());
        assertEquals(expectedReason, error.getReason());
    }

    private record Change(List<String> ranges, boolean discovery) {}

    private record Attempt(Change proposed, OnvifNetworkSettings.Policy saved, ResponseStatusException rejection) {}
}
