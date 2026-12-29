package io.github.lunasaw.voglander.web.maintenance;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.util.ReflectionTestUtils;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONObject;

import io.github.lunasaw.voglander.repository.config.SqliteSchemaInitializer;

@ExtendWith(OutputCaptureExtension.class)
class EventMaintenanceCommandTest {
    private final CapturedOutput output;

    EventMaintenanceCommandTest(CapturedOutput output) {
        this.output = output;
    }

    @TempDir
    Path directory;
    private Path config;
    private JdbcTemplate jdbc;

    @BeforeEach
    void prepare() throws Exception {
        Files.setPosixFilePermissions(directory, PosixFilePermissions.fromString("rwx------"));
        String url = "jdbc:sqlite:" + directory.resolve("site.db").toAbsolutePath();
        var source = new DriverManagerDataSource(url);
        var initializer = new SqliteSchemaInitializer();
        ReflectionTestUtils.setField(initializer, "dataSource", source);
        initializer.initSchemaIfEmpty();
        jdbc = new JdbcTemplate(source);
        // The application schema seeds the administrator's site grant. Maintenance command
        // assertions exercise grants created by the request itself, so start this isolated
        // fixture without the stock ACL row.
        jdbc.update("DELETE FROM tb_event_resource_acl");
        jdbc.update("UPDATE tb_role SET status=0 WHERE role_name='系统管理员'");
        config = write("deployment.properties", "voglander.site-id=site-a\nspring.datasource.url=" + url + "\n");
        jdbc.update("INSERT INTO tb_device (device_id, type, ip, port, server_ip) VALUES (?, 2, ?, ?, ?)",
            "NVR-A", "192.0.2.2", 5060, "192.0.2.1");
        for (String id : new String[] {"A", "B"}) {
            jdbc.update("INSERT INTO tb_device_channel (device_id, channel_id) VALUES (?, ?)", "NVR-A", id);
        }
    }

    private Path write(String filename, String text) throws Exception {
        Path file = Files.writeString(directory.resolve(filename), text);
        return Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-------"));
    }

    @Test
    void inspectIsAnIsolatedNonWebEntryPointWithNoRegistrationOrBusinessWrites() throws Exception {
        Path request = write("inspect.properties", "batch=preflight\nsite=site-a\n1.action=inspect\n");
        Path report = directory.resolve("inspect.jsonl");
        int status = EventMaintenanceCommand.run("--config", config.toString(),
            "--request", request.toString(), "--receipt", report.toString());
        assertEquals(0, status);
        assertEquals(PosixFilePermissions.fromString("rw-------"), Files.getPosixFilePermissions(report));
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM tb_device_registration_identity", Integer.class));
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM tb_event", Integer.class));
        var findings = result(report, "before").getJSONArray("findings");
        assertTrue(findings.contains("MENU_PRESENT"));
        assertTrue(findings.contains("MIGRATION_RECORDED:1.0.50-device-event-menu"));

        // Model a real pre-menu deployment. Even if the event tables exist, inspection must never seed menu grants.
        jdbc.update("DELETE FROM tb_role_menu WHERE menu_id=503");
        assertEquals(1, jdbc.update("DELETE FROM tb_menu WHERE id=503 AND menu_code='DeviceEventList'"));
        assertEquals(1, jdbc.update("DELETE FROM schema_migration_history WHERE migration_key='1.0.50-device-event-menu'"));
        var beforeUpgrade = inspect().getJSONArray("findings");
        assertTrue(beforeUpgrade.contains("MENU_PENDING"));
        assertTrue(beforeUpgrade.contains("MIGRATION_UNRECORDED:1.0.50-device-event-menu"));
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM tb_menu WHERE id=503", Integer.class));
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM tb_role_menu WHERE menu_id=503", Integer.class));
    }

    private int sequence;

    private Path request(String fields) throws Exception {
        return write("request-" + ++sequence + ".properties", "batch=test-" + sequence + "\nsite=site-a\n" + fields);
    }

    private Path invoke(Path input, int expected, String... options) throws Exception {
        Path file = directory.resolve("receipt-" + ++sequence + ".jsonl");
        var args = new ArrayList<>(List.of("--config", config.toString(), "--request", input.toString(),
            "--receipt", file.toString()));
        args.addAll(List.of(options));
        int status = EventMaintenanceCommand.run(args.toArray(String[]::new));
        assertEquals(expected, status, () -> "Unexpected maintenance status for " + input.getFileName());
        return file;
    }

    private Path apply(Path input, Path preview, int expected) throws Exception {
        return invoke(input, expected, "--apply", preview.toString(), "--site", "site-a");
    }

    private Path commit(String fields) throws Exception {
        Path input = request(fields);
        Path receipt = apply(input, invoke(input, 0), 0);
        assertEquals("OK", first(invoke(input, 0, "--verify", receipt.toString())).getString("status"));
        return receipt;
    }

    private JSONObject first(Path receipt) throws Exception {
        return JSON.parseObject(Files.readAllLines(receipt).get(0));
    }

    private JSONObject inspect() throws Exception {
        return first(invoke(request("1.action=inspect\n1.deviceId=NVR-A\n"), 0))
            .getJSONObject("result").getJSONObject("before");
    }

    private String assetVersion() throws Exception {
        return inspect().getJSONArray("assets").getJSONObject(0).getString("assetVersion");
    }

    private String reconcile() throws Exception {
        return "1.action=reconcile\n1.deviceId=NVR-A\n1.assetVersion=" + assetVersion()
            + "\n1.confirmedChannels=A,B\n1.reason=verified catalog\n";
    }

    private JSONObject active(String channel) throws Exception {
        var rows = inspect().getJSONArray("registrations");
        for (int i = 0; i < rows.size(); i++) {
            var row = rows.getJSONObject(i);
            if (Objects.equals(channel, row.getString("channelId")) && "ACTIVE".equals(row.getString("status"))) {
                return row;
            }
        }
        throw new AssertionError("Active identity not found");
    }

    private static String target(JSONObject row) {
        String text = "1.deviceId=NVR-A\n1.registrationId=" + row.getString("registrationId")
            + "\n1.authVersion=" + row.getLongValue("authVersion") + "\n";
        if (row.getString("channelId") != null) {
            text += "1.channelId=" + row.getString("channelId") + "\n1.channelRegistrationId="
                + row.getString("channelRegistrationId") + "\n";
        }
        return text;
    }

    private int count(String table) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM " + table, Integer.class);
    }

    private void assertNoBusinessEvents() {
        assertEquals(0, count("tb_event"));
        assertEquals(0, count("tb_event_signal"));
        assertEquals(0, count("tb_event_source_state"));
    }

    @Test
    void reconciliationUsesStableAssetVersionsAndAtomicSubtreesAndNeverCreatesAnEvent() throws Exception {
        Path request = request(reconcile());
        Path preview = invoke(request, 0);
        assertTrue(Files.readString(preview).contains("ADD_CHANNEL:B"));
        assertEquals(0, count("tb_device_registration_identity"));
        // Simulate discovering a concurrent registration after the preview. Reconciliation must never retire it.
        jdbc.execute("""
            CREATE TRIGGER unexpected_child AFTER INSERT ON tb_device_registration_identity
            BEGIN
                INSERT INTO tb_channel_registration_identity
                    (channel_registration_id, site_id, registration_id, protocol, device_id, channel_id,
                     channel_fingerprint, status, auth_version, created_at, updated_at)
                VALUES (lower(hex(randomblob(16))), NEW.site_id, NEW.registration_id, NEW.protocol, NEW.device_id,
                        'A', lower(hex(randomblob(32))), 'ACTIVE', 1, NEW.created_at, NEW.updated_at);
            END
            """);
        assertEquals("CHANNEL_CONFLICT", first(apply(request, preview, 1)).getString("diagnostic"));
        assertEquals(0, count("tb_device_registration_identity"));
        assertEquals(0, count("tb_channel_registration_identity"));
        jdbc.execute("DROP TRIGGER unexpected_child");
        jdbc.execute("""
            CREATE TRIGGER fail_second BEFORE INSERT ON tb_channel_registration_identity WHEN NEW.channel_id='B'
            BEGIN SELECT RAISE(ABORT,'synthetic failure'); END
            """);
        Path failed = apply(request, preview, 1);
        assertEquals("STORAGE_FAILURE_REINSPECT", first(failed).getString("diagnostic"));
        assertEquals(0, count("tb_device_registration_identity"));
        assertEquals(0, count("tb_channel_registration_identity"));
        jdbc.execute("DROP TRIGGER fail_second");
        Path committed = apply(request, preview, 0);
        String id = active(null).getString("registrationId");
        assertEquals(id, active("A").getString("registrationId"));
        assertEquals(id, active("B").getString("registrationId"));
        assertTrue(Files.readString(apply(request, preview, 0)).contains("REUSE_DEVICE"));
        assertEquals(1, count("tb_device_registration_identity"));
        assertEquals(2, count("tb_channel_registration_identity"));
        assertEquals(0, count("tb_event_resource_acl"));
        invoke(request, 0, "--verify", committed.toString());
        jdbc.update("UPDATE tb_device SET ip='192.0.2.8' WHERE device_id='NVR-A'");
        assertEquals("ASSET_VERSION_CHANGED", first(apply(request, preview, 1)).getString("diagnostic"));
        assertEquals("ENDPOINT_CONFLICT", first(invoke(request(reconcile()), 1)).getString("diagnostic"));
        assertEquals("READBACK_CHANGED", first(invoke(request, 1, "--verify", committed.toString())).getString("diagnostic"));
        assertEquals(id, active(null).getString("registrationId"));
        assertNoBusinessEvents();
    }

    @Test
    void zoneAndPhysicalRotationKeepOldIdentitiesAndNeverTrustTheStaleCatalog() throws Exception {
        commit(reconcile());
        JSONObject original = active(null);
        String id = original.getString("registrationId");
        String fields = "1.action=set-zone\n1.reason=confirmed\n1.expectedZone=NONE\n" + target(original);
        Path wrong = request(fields + "1.zone=+08:00\n");
        assertEquals("INVALID_IANA_ZONE", first(invoke(wrong, 1)).getString("diagnostic"));
        Path stale = request(fields + "1.zone=Asia/Tokyo\n");
        Path preview = invoke(stale, 0);
        commit(fields + "1.zone=Asia/Shanghai\n");
        assertEquals("AUTH_VERSION_CHANGED", first(apply(stale, preview, 1)).getString("diagnostic"));
        assertEquals(id, active(null).getString("registrationId"));
        assertEquals(2, active("A").getLongValue("authVersion"));
        Path rotated = commit("1.action=set-zone\n1.reason=timezone changed\n1.expectedZone=Asia/Shanghai\n"
            + target(active(null)) + "1.zone=Asia/Tokyo\n");
        assertTrue(Files.readString(rotated).contains("CONFIRM_CHANNEL_OWNERSHIP:A"));
        assertTrue(inspect().getJSONArray("findings").contains("CHANNEL_NOT_REGISTERED:NVR-A/A"));
        assertNotEquals(id, active(null).getString("registrationId"));
        assertEquals("Asia/Tokyo", active(null).getString("zone"));
        assertEquals(0, jdbc.queryForObject(
            "SELECT COUNT(*) FROM tb_channel_registration_identity WHERE status='ACTIVE'", Integer.class));
        assertEquals(2, jdbc.queryForObject(
            "SELECT COUNT(*) FROM tb_channel_registration_identity WHERE status='RETIRED'", Integer.class));
        commit("1.action=rotate\n1.reason=replaced device\n1.assetVersion=" + assetVersion() + "\n" + target(active(null)));
        assertNull(active(null).getString("zone"));
        assertEquals("Asia/Shanghai", jdbc.queryForObject(
            "SELECT time_zone FROM tb_device_registration_identity WHERE registration_id=?", String.class, id));
        commit(reconcile());
        assertEquals(active(null).getString("registrationId"), active("A").getString("registrationId"));
        assertNoBusinessEvents();
    }

    @Test
    void onlyCurrentExplicitlyConfirmedChannelsAreAcceptedAndAnInvalidDeviceCannotRollBackEarlierItems() throws Exception {
        jdbc.update("INSERT INTO tb_device_channel (device_id, channel_id) VALUES ('orphan', 'A')");
        jdbc.update("INSERT INTO tb_device (device_id, type, ip, port, server_ip) VALUES ('invalid', 42, 'x', 1, 'x')");
        String inspection = Files.readString(invoke(request("1.action=inspect\n"), 0));
        assertTrue(inspection.contains("ORPHAN_CHANNEL:orphan/A"));
        assertTrue(inspection.contains("UNKNOWN_PROTOCOL:invalid"));
        assertTrue(inspection.contains("AMBIGUOUS_CHANNEL:NVR-A/A"));
        assertEquals("CHANNEL_MISSING_OR_AMBIGUOUS", first(invoke(request(reconcile()), 1)).getString("diagnostic"));
        String fields = reconcile().replace("confirmedChannels=A,B", "confirmedChannels=B")
            + "2.action=reconcile\n2.deviceId=missing\n2.reason=missing\n2.assetVersion=" + "0".repeat(64) + "\n";
        Path batch = request(fields);
        Path preview = invoke(batch, 1);
        Path receipt = apply(batch, preview, 1);
        assertEquals("OK", first(receipt).getString("status"));
        var failed = JSON.parseObject(Files.readAllLines(receipt).get(1));
        assertEquals("FAILED", failed.getString("status"));
        assertEquals("B", active("B").getString("channelId"));
        assertEquals(1, count("tb_channel_registration_identity"));
        assertNoBusinessEvents();
    }

    private void actors() {
        jdbc.update("INSERT INTO tb_role (id,role_name) VALUES (91, 'enabled')");
        jdbc.update("INSERT INTO tb_user (id, username, password) VALUES (81, 'observer', 'disabled-login')");
        jdbc.update("INSERT INTO tb_user_role (user_id, role_id) VALUES (81, 91)");
        assertEquals(503, jdbc.queryForObject("SELECT id FROM tb_menu WHERE menu_code='DeviceEventList'", Integer.class));
        jdbc.update("INSERT INTO tb_role_menu (role_id,menu_id) SELECT 91, id FROM tb_menu WHERE menu_code IN ('Device','DeviceEventList')");
    }

    private String grant(String principal, int id, String effect, JSONObject channel) {
        String rule = "1.action=grant\n1.reason=authorized\n1.principal=" + principal + "\n1.principalId=" + id
            + "\n1.effect=" + effect + "\n";
        return rule + (channel == null ? "1.scope=SITE\n" : "1.scope=CHANNEL\n" + target(channel));
    }

    private String version(JSONObject rule) {
        return "1.aclId=" + rule.getString("aclId") + "\n1.expectedEffect=" + rule.getString("effect")
            + "\n1.updatedAt=" + rule.getString("updatedAt") + "\n";
    }

    private JSONObject result(Path receipt, String view) throws Exception {
        return first(receipt).getJSONObject("result").getJSONObject(view);
    }

    private JSONObject rule(Path receipt) throws Exception {
        return result(receipt, "after").getJSONArray("rules").getJSONObject(0);
    }

    @Test
    void partialRolePermissionUserDenyAndRevokeShowTheActualRestoredScope() throws Exception {
        actors();
        commit(reconcile());
        JSONObject a = active("A");
        String allow = grant("ROLE", 91, "ALLOW", a);
        Path input = request(allow);
        Path preview = invoke(input, 0);
        JSONObject scope = result(preview, "after").getJSONArray("access").getJSONObject(1);
        assertTrue(scope.getBooleanValue("menu"));
        assertTrue(scope.getBooleanValue("functionPermission"));
        assertEquals("SCOPED", scope.getString("mode"));
        assertTrue(scope.getJSONArray("allowedRegistrations").isEmpty());
        assertEquals(List.of(a.getString("registrationId") + "/" + a.getString("channelRegistrationId")),
            scope.getJSONArray("allowedChannels"));
        assertEquals(0, count("tb_event_resource_acl"));
        var firstRule = rule(apply(input, preview, 0));
        assertEquals(firstRule, rule(apply(input, preview, 0)));
        assertEquals(1, count("tb_event_resource_acl"));

        String deny = grant("USER", 81, "DENY", a);
        Path denied = commit(deny);
        assertEquals("DENIED", result(denied, "after").getJSONArray("access").getJSONObject(0).getString("mode"));
        JSONObject deniedRule = rule(denied);
        Path revoke = request(deny.replace("1.effect=DENY\n", "").replace("action=grant", "action=revoke") + version(deniedRule));
        Path withdrawal = invoke(revoke, 0);
        assertEquals("DENIED", result(withdrawal, "before").getJSONArray("access").getJSONObject(0).getString("mode"));
        assertEquals("SCOPED", result(withdrawal, "after").getJSONArray("access").getJSONObject(0).getString("mode"));
        assertTrue(result(apply(revoke, withdrawal, 0), "after").getJSONArray("rules").isEmpty());
        assertEquals(1, count("tb_event_resource_acl"));
        assertTrue(Files.readString(invoke(request(grant("ROLE", 91, "ALLOW", null)), 0))
            .contains("SITE_INCLUDES_HISTORY_AND_FUTURE_REGISTRATIONS"));
        assertNoBusinessEvents();
    }

    @Test
    void sameNumberChannelRotationPreservesHistoryAndNeverCopiesAclToANewGeneration() throws Exception {
        actors();
        commit(reconcile());
        JSONObject old = active("A");
        JSONObject b = active("B");
        String oldGrant = grant("ROLE", 91, "ALLOW", old);
        commit(oldGrant);
        String rotation = "1.action=rotate\n1.reason=replaced camera\n1.assetVersion=" + assetVersion() + "\n" + target(old);
        commit(rotation);
        assertEquals(b, active("B"));
        JSONObject replacement = active("A");
        assertNotEquals(old.getString("channelRegistrationId"), replacement.getString("channelRegistrationId"));
        assertEquals(1, count("tb_event_resource_acl"));
        assertEquals(old.getString("channelRegistrationId"),
            jdbc.queryForObject("SELECT channel_registration_id FROM tb_event_resource_acl", String.class));
        assertEquals("AUTH_VERSION_CHANGED", first(invoke(request(oldGrant), 1)).getString("diagnostic"));
        old.put("authVersion", 2L);
        assertEquals("GENERATION_MISMATCH",
            first(invoke(request(grant("USER", 81, "DENY", old)), 1)).getString("diagnostic"));
        commit(grant("USER", 81, "DENY", old) + "1.historical=true\n");
        assertEquals("REGISTRATION_MISMATCH", first(invoke(request(grant("USER", 81, "ALLOW", replacement)
            .replace("1.channelId=A", "1.channelId=B")), 1)).getString("diagnostic"));
        commit(grant("USER", 81, "ALLOW", replacement));
        assertEquals(3, count("tb_event_resource_acl"));
        assertNoBusinessEvents();
    }

    @Test
    void staleRuleAndRegistrationVersionsAndDisabledPrincipalsFailWithoutLosingManualChanges() throws Exception {
        actors();
        commit(reconcile());
        JSONObject a = active("A");
        String deny = grant("USER", 81, "DENY", a);
        String allow = grant("USER", 81, "ALLOW", a);
        Path first = request(allow);
        Path firstPreview = invoke(first, 0);
        JSONObject before = rule(commit(deny));
        assertEquals("RULE_VERSION_REQUIRED", first(apply(first, firstPreview, 1)).getString("diagnostic"));
        Path withdraw = request(deny.replace("1.effect=DENY\n", "").replace("action=grant", "action=revoke") + version(before));
        Path preview = invoke(withdraw, 0);
        JSONObject updated = rule(commit(allow + version(before)));
        JSONObject changedBack = rule(commit(deny + version(updated)));
        assertNotEquals(before.getString("updatedAt"), changedBack.getString("updatedAt"));
        assertEquals("RULE_VERSION_CHANGED", first(apply(withdraw, preview, 1)).getString("diagnostic"));
        assertEquals("DENY", jdbc.queryForObject("SELECT effect FROM tb_event_resource_acl", String.class));
        Path change = request(allow + version(changedBack));
        Path ready = invoke(change, 0);
        jdbc.update("UPDATE tb_user SET status=0 WHERE id=81");
        assertEquals("PRINCIPAL_DISABLED_OR_UNKNOWN", first(apply(change, ready, 1)).getString("diagnostic"));
        jdbc.update("UPDATE tb_role SET status=0 WHERE id=91");
        assertEquals("PRINCIPAL_DISABLED_OR_UNKNOWN",
            first(invoke(request(grant("ROLE", 91, "ALLOW", a)), 1)).getString("diagnostic"));
        assertEquals("DENY", jdbc.queryForObject("SELECT effect FROM tb_event_resource_acl", String.class));
        assertEquals(1, count("tb_event_resource_acl"));
    }

    @Test
    void protectedInputWrongSiteAlteredBatchAndUnmigratedDatabaseNeverWrite() throws Exception {
        Path input = request(reconcile());
        Path preview = invoke(input, 0);
        invoke(input, 2, "--apply", preview.toString(), "--site", "other-site");
        invoke(input, 2, "--apply", preview.toString());
        Path otherBatch = request(reconcile());
        apply(otherBatch, preview, 2);
        Path malformed = request(reconcile() + "1.wholeSite=true\n");
        invoke(malformed, 2);
        Path wrong = write("wrong.properties", "site=other\nbatch=wrong\n1.action=inspect\n");
        invoke(wrong, 2);
        Files.setPosixFilePermissions(input, PosixFilePermissions.fromString("rw-r--r--"));
        invoke(input, 2);
        Path publicLink = Files.createSymbolicLink(directory.resolve("linked"), otherBatch);
        invoke(publicLink, 2);
        assertEquals(0, count("tb_device_registration_identity"));
        Path empty = Files.createFile(directory.resolve("empty.db"));
        config = write("empty.properties", "voglander.site-id=site-a\nspring.datasource.url=jdbc:sqlite:" + empty + "\n");
        var failure = first(invoke(request("1.action=inspect\n"), 1));
        assertEquals("MIGRATION_REQUIRED", failure.getString("diagnostic"));
        assertTrue(failure.toJSONString().contains("MISSING_TABLE:tb_event"));
        assertEquals(0, Files.size(empty));
        config = write("missing.properties", "voglander.site-id=site-a\nspring.datasource.url=jdbc:sqlite:"
            + directory.resolve("missing.db") + "\n");
        invoke(request("1.action=inspect\n"), 2);
        assertFalse(Files.exists(directory.resolve("missing.db")));
    }

    @Test
    void commandLogsNeverExposeDeviceOrRuleOrDriverDiagnostics() throws Exception {
        actors();
        commit(reconcile());
        JSONObject parent = active(null);
        var fields = grant("USER", 81, "ALLOW", null).replace("scope=SITE", "scope=DEVICE") + target(parent);
        Path receipt = commit(fields);
        JSONObject added = rule(receipt);
        assertEquals(List.of(parent.getString("registrationId")),
            result(receipt, "after").getJSONArray("access").getJSONObject(0).getJSONArray("allowedRegistrations"));
        String revert = fields.replace("1.effect=ALLOW\n", "").replace("action=grant", "action=revoke") + version(added);
        Path input = request(revert);
        Path preview = invoke(input, 0);
        jdbc.execute("""
            CREATE TRIGGER deny_withdraw BEFORE DELETE ON tb_event_resource_acl
            BEGIN SELECT RAISE(ABORT,'sensitive diagnostic marker'); END
            """);
        var failure = apply(input, preview, 1);
        assertEquals("STORAGE_FAILURE_REINSPECT", first(failure).getString("diagnostic"));
        String logs = output.getAll();
        assertTrue(logs.contains("Event maintenance APPLY"));
        for (String value : List.of("NVR-A", "192.0.2.2", "disabled-login", "sensitive diagnostic marker",
                "authorized", "allowedRegistrations", parent.getString("registrationId"), added.getString("aclId"))) {
            assertFalse(logs.contains(value));
        }
        assertFalse(Files.readString(failure).contains("sensitive diagnostic marker"));
        assertFalse(Files.readString(receipt).contains("disabled-login"));
        assertFalse(Files.readString(receipt).contains("192.0.2.2"));
        assertEquals(1, count("tb_event_resource_acl"));
    }

    @Test
    void inspectionTraversesSparsePrimaryKeysAndReportsMigrationReadiness() throws Exception {
        jdbc.execute("""
            WITH RECURSIVE seq(i) AS (SELECT 1 UNION ALL SELECT i+1 FROM seq WHERE i<201)
            INSERT INTO tb_device (id,device_id,type,ip,port,server_ip)
            SELECT 1000+2*i,'asset-'||i,2,'192.0.2.3',5060,'192.0.2.1' FROM seq
            """);
        jdbc.execute("""
            WITH RECURSIVE seq(i) AS (SELECT 1 UNION ALL SELECT i+1 FROM seq WHERE i<201)
            INSERT INTO tb_device_channel (id,device_id,channel_id)
            SELECT 1000+2*i,'asset-'||i,'channel-'||i FROM seq
            """);
        var view = result(invoke(request("1.action=inspect\n"), 0), "before");
        var assets = view.getJSONArray("assets");
        assertEquals(202, assets.size());
        assertTrue(view.getJSONArray("findings").contains("DEVICE_NOT_REGISTERED:asset-201"));
        assertEquals("asset-201", assets.getJSONObject(201).getString("deviceId"));
        assertEquals(List.of("channel-201"), assets.getJSONObject(201).getJSONArray("channels"));
        assertTrue(view.getJSONArray("findings").contains("REQUIRED_TABLES_PRESENT"));
        assertTrue(view.getJSONArray("findings").contains("MIGRATION_RECORDED:1.0.48-event-platform-prerequisites"));
        assertTrue(view.getJSONArray("findings").contains("MIGRATION_RECORDED:1.0.49-device-events"));
        jdbc.update("DELETE FROM schema_migration_history WHERE migration_key='1.0.49-device-events'");
        assertTrue(inspect().getJSONArray("findings").contains("MIGRATION_UNRECORDED:1.0.49-device-events"));
        assertNoBusinessEvents();
    }

    @Test
    void concurrentConflictingFirstGrantsProduceOneWinnerAndOneExplicitRejection() throws Exception {
        actors();
        commit(reconcile());
        JSONObject channel = active("A");
        Path allow = request(grant("ROLE", 91, "ALLOW", channel));
        Path deny = request(grant("ROLE", 91, "DENY", channel));
        Path allowPreview = invoke(allow, 0);
        Path denyPreview = invoke(deny, 0);
        Path allowOut = directory.resolve("allow.jsonl");
        Path denyOut = directory.resolve("deny.jsonl");
        var barrier = new java.util.concurrent.CyclicBarrier(2);
        var pool = java.util.concurrent.Executors.newFixedThreadPool(2);
        try {
            var first = pool.submit(() -> writeAtBarrier(barrier, allow, allowPreview, allowOut));
            var second = pool.submit(() -> writeAtBarrier(barrier, deny, denyPreview, denyOut));
            int allowed = first.get(15, java.util.concurrent.TimeUnit.SECONDS);
            int denied = second.get(15, java.util.concurrent.TimeUnit.SECONDS);
            assertEquals(1, allowed + denied);
            assertEquals("RULE_VERSION_REQUIRED", first(allowed == 1 ? allowOut : denyOut).getString("diagnostic"));
            assertEquals(1, count("tb_event_resource_acl"));
            assertEquals(allowed == 0 ? "ALLOW" : "DENY", jdbc.queryForObject(
                "SELECT effect FROM tb_event_resource_acl", String.class));
        } finally {
            pool.shutdownNow();
            assertTrue(pool.awaitTermination(5, java.util.concurrent.TimeUnit.SECONDS));
        }
    }

    private int writeAtBarrier(java.util.concurrent.CyclicBarrier barrier, Path request, Path preview, Path output)
            throws Exception {
        barrier.await(5, java.util.concurrent.TimeUnit.SECONDS);
        return EventMaintenanceCommand.run("--config", config.toString(), "--request", request.toString(),
            "--receipt", output.toString(), "--apply", preview.toString(), "--site", "site-a");
    }
}
