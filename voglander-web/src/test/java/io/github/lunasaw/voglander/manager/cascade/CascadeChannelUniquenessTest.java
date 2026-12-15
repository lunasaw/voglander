package io.github.lunasaw.voglander.manager.cascade;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import io.github.lunasaw.gb28181.common.entity.control.DeviceControlGuard;
import io.github.lunasaw.gb28181.common.entity.query.DeviceRecordQuery;
import io.github.lunasaw.voglander.BaseAsyncTest;
import io.github.lunasaw.voglander.common.constant.cascade.CascadeConstant;
import io.github.lunasaw.voglander.intergration.wrapper.gb28181.cascade.CascadeControlHandler;
import io.github.lunasaw.voglander.intergration.wrapper.gb28181.cascade.CascadeQueryHandler;
import io.github.lunasaw.voglander.intergration.wrapper.gb28181.server.command.alarm.VoglanderServerAlarmCommand;
import io.github.lunasaw.voglander.intergration.wrapper.gb28181.server.command.device.VoglanderServerDeviceCommand;
import io.github.lunasaw.voglander.intergration.wrapper.gb28181.server.command.guard.VoglanderServerGuardCommand;
import io.github.lunasaw.voglander.intergration.wrapper.gb28181.server.command.record.VoglanderServerRecordCommand;
import io.github.lunasaw.voglander.intergration.wrapper.gb28181.cascade.CascadeRecordRequestScheduler;
import io.github.lunasaw.voglander.intergration.wrapper.gb28181.server.command.ChannelArchiveCommand;
import io.github.lunasaw.voglander.manager.domaon.dto.cascade.CascadeChannelDTO;
import io.github.lunasaw.voglander.manager.manager.CascadeChannelManager;
import io.github.lunasaw.voglander.manager.manager.CascadeRecordRequestManager;
import io.github.lunasaw.voglander.manager.manager.CascadePlatformManager;
import io.github.lunasaw.voglander.manager.manager.OnvifDeviceManager;
import io.github.lunasaw.voglander.manager.domaon.dto.cascade.CascadePlatformDTO;
import io.github.lunasaw.voglander.intergration.wrapper.gb28181.cascade.CascadeArchiveSource;
import io.github.lunasaw.voglander.support.UniqueKeyFactory;

/** #360：使用独立事务，验证提交后的真实映射和录像请求。 */
class CascadeChannelUniquenessTest extends BaseAsyncTest {

    @Autowired private CascadeChannelManager channels;
    @Autowired private CascadeRecordRequestManager records;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private OnvifDeviceManager onvif;
    @Autowired private CascadePlatformManager configuredPlatforms;
    /* 超时清理由独立任务负责，避免它在转发和 PENDING 回读之间运行。 */
    @MockitoBean private CascadeRecordRequestScheduler timeoutScheduler;

    private final String upper = UniqueKeyFactory.deviceId();
    private final String other = UniqueKeyFactory.deviceId();
    private final CascadePlatformManager upperPlatforms = mock(CascadePlatformManager.class);
    private final ChannelArchiveCommand command = mock(ChannelArchiveCommand.class);

    private final List<String> assets = new ArrayList<>();
    private final List<String> registrations = new ArrayList<>();

    @AfterEach
    void cleanup() {
        jdbc.update("DELETE FROM tb_cascade_record_request WHERE platform_id IN (?, ?)", upper, other);
        jdbc.update("DELETE FROM tb_cascade_channel WHERE platform_id IN (?, ?)", upper, other);
        jdbc.update("DELETE FROM tb_cascade_platform WHERE platform_id IN (?, ?)", upper, other);
        assets.forEach(id -> jdbc.update("DELETE FROM tb_device WHERE device_id=?", id));
        registrations.forEach(id -> jdbc.update("DELETE FROM tb_onvif_device WHERE id=?", id));
    }

    @Test
    void writesUseRealOwnershipAndKeepBatchAndEditRules() {
        String gb = asset("onvif-depot-" + upper, 1);
        String oldOnvif = registeredAsset("old-" + upper, 3);
        String unregistered = asset("unregistered-" + upper, 3);

        long first = channels.add(binding(gb, "gb-main", "ordinary-alias"));
        assertEquals("ordinary-alias", channels.getById(first).getCascadeChannelId());
        assertEquals(2, channels.batchBind(List.of(binding(gb, "gb-main", "ignored"),
            binding(gb, "gb-second", "ordinary-batch"), binding(unregistered, "generic", "type-three"))));
        assertEquals(gb, channels.getByPlatformAndChannel(upper, "gb-second").getLocalDeviceId());
        assertEquals(unregistered, channels.getByPlatformAndChannel(upper, "generic").getLocalDeviceId());

        String numeric = "34020000001310000007";
        long enrolled = channels.add(binding(oldOnvif, oldOnvif, numeric));
        var patch = new CascadeChannelDTO();
        patch.setId(enrolled);
        patch.setCascadeChannelId("illegal");
        assertThrows(IllegalArgumentException.class, () -> channels.update(patch));
        patch.setCascadeChannelId(numeric);
        patch.setLocalDeviceId(gb);
        assertThrows(IllegalArgumentException.class, () -> channels.update(patch));
        assertEquals(oldOnvif, channels.getById(enrolled).getLocalDeviceId());
        assertEquals(numeric, channels.getById(enrolled).getCascadeChannelId());

        var ordinary = new CascadeChannelDTO();
        ordinary.setId(first);
        ordinary.setCascadeChannelId("edited");
        assertTrue(channels.update(ordinary));
        assertEquals("edited", channels.getById(first).getCascadeChannelId());
        ordinary.setLocalDeviceId(oldOnvif);
        assertTrue(channels.update(ordinary));
        assertEquals(gb, channels.getById(first).getLocalDeviceId());
    }

    @Test
    void rejectsMissingAndConflictingAssetsAndRollsBackTheBatch() {
        String gb = asset("gb-" + upper, 2);
        String orphan = registration("orphan-" + upper);
        String conflict = registeredAsset("wrong-type-" + upper, 1);
        assertThrows(IllegalArgumentException.class,
            () -> channels.add(binding("missing-" + upper, "missing", "missing")));
        assertThrows(IllegalArgumentException.class, () -> channels.add(binding(orphan, orphan, "34020000001310000005")));
        assertThrows(IllegalArgumentException.class, () -> channels.add(binding(conflict, conflict, "34020000001310000006")));
        assertThrows(IllegalArgumentException.class, () -> channels.add(binding(gb, orphan, "34020000001310000005")));
        String foreign = "foreign-channel-" + upper;
        jdbc.update("INSERT INTO tb_device_channel (device_id, channel_id) VALUES (?, ?)", conflict, foreign);
        try {
            assertThrows(IllegalArgumentException.class, () -> channels.add(binding(gb, foreign, "foreign")));
        } finally {
            jdbc.update("DELETE FROM tb_device_channel WHERE device_id=? AND channel_id=?", conflict, foreign);
        }
        assertThrows(IllegalArgumentException.class,
            () -> channels.batchBind(List.of(binding(gb, "valid", "valid"), binding(conflict, conflict, "34020000001310000006"))));
        assertTrue(channels.listByPlatformId(upper).isEmpty());

        var channelOnly = binding("", "old-without-device", "legacy");
        assertNotNull(channels.add(channelOnly));
        assertEquals("", channels.getByPlatformAndChannel(upper, "old-without-device").getLocalDeviceId());
    }

    @Test
    void recordQueryUsesVerifiedGbTargetAndDropsUnregisteredTypeThreeAndUnknownUpper() {
        String gb = asset("onvif-" + UUID.randomUUID(), 1);
        String loose = asset("loose-" + upper, 3);
        var first = channels.getById(channels.add(binding(gb, gb, "34020000001310000008")));
        var second = channels.getById(channels.add(binding(loose, "loose-channel", "loose")));
        when(command.reserveQuerySn()).thenReturn("400091", "400092");

        query(first.getCascadeChannelId(), "1");
        verifyNoInteractions(command);
        allowUpper();
        query(second.getCascadeChannelId(), "2");
        verifyNoInteractions(command);
        assertForwarded(first, "3", "400091");
    }

    @Test
    void recordQueryUsesRegisteredLegacyArchiveAdapterWithoutForwardingToGb() {
        String enrolled = registeredAsset("arch-" + upper, 3);
        assertEquals("arch-" + upper, onvif.getCascadeRegistration(enrolled, enrolled).id());
        assertNull(onvif.getCascadeRegistration(enrolled, "another-channel"));
        String alias = "34020000001310000009";
        allowUpper();
        // Historical rows can exist even when old application writes would reject the ID.
        jdbc.update("INSERT INTO tb_cascade_channel (platform_id, local_device_id, local_channel_id, cascade_channel_id, enabled) VALUES (?, ?, ?, ?, 1)",
            upper, enrolled, enrolled, alias);
        var archive = mock(CascadeArchiveSource.class);
        when(archive.supports(3)).thenReturn(true);
        when(archive.catalog(any(), any(), any())).thenReturn(List.of());
        var result = query(alias, "4", List.of(archive));
        assertNotNull(result);
        assertEquals(alias, result.getDeviceId());
        assertEquals("4", result.getSn());
        verifyNoInteractions(command);
    }

    @Test
    void legacyControlConstructorRequiresTheActualUpperToBeActiveAndRegistered() {
        String gb = asset("onvif-gb-" + upper, 1);
        String alias = "existing-gb";
        channels.add(binding(gb, "existing-channel", alias));
        var guard = mock(VoglanderServerGuardCommand.class);
        var handler = new CascadeControlHandler(channels, mock(VoglanderServerRecordCommand.class),
            guard, mock(VoglanderServerAlarmCommand.class), mock(VoglanderServerDeviceCommand.class));
        var command = new DeviceControlGuard();
        command.setDeviceId(alias);
        command.setGuardCmd("SetGuard");

        handler.onGuard(upper, command);
        verifyNoInteractions(guard);

        var upperConfig = new CascadePlatformDTO();
        upperConfig.setPlatformId(upper);
        upperConfig.setPlatformIp("127.0.0.1");
        upperConfig.setPlatformPort(15060);
        upperConfig.setPlatformDomain("3402000000");
        upperConfig.setLocalClientId(UniqueKeyFactory.deviceId());
        upperConfig.setEnabled(1);
        upperConfig.setRegisterStatus(CascadeConstant.RegisterStatus.OFFLINE);
        long platformPk = configuredPlatforms.add(upperConfig);
        handler.onGuard(upper, command);
        verifyNoInteractions(guard);

        assertTrue(configuredPlatforms.updateRegisterStatus(platformPk, CascadeConstant.RegisterStatus.ONLINE));
        handler.onGuard(upper, command);
        verify(guard).controlDeviceGuard(gb, "SetGuard");
    }

    private void allowUpper() {
        var platform = new CascadePlatformDTO();
        platform.setPlatformId(upper);
        platform.setEnabled(1);
        platform.setRegisterStatus(1);
        when(upperPlatforms.getByPlatformId(upper)).thenReturn(platform);
    }

    private String asset(String id, int type) {
        jdbc.update("INSERT INTO tb_device(device_id, type, ip, port, server_ip) VALUES (?, ?, ?, ?, ?)",
            id, type, "127.0.0.1", 5060, "cascade-test-node");
        assets.add(id);
        return id;
    }

    private String registration(String id) {
        jdbc.update("INSERT INTO tb_onvif_device(id, label, server_id, endpoint) VALUES (?, ?, ?, ?)",
            id, "cascade-test", "cascade-test-node", "http://127.0.0.1/" + id);
        registrations.add(id);
        return "onvif-" + id;
    }

    private String registeredAsset(String id, int type) {
        return asset(registration(id), type);
    }

    @Test
    void rejectsExplicitAndDefaultAliasCollisions() {
        var first = channels.add(binding("local-A", "shared"));
        var before = channels.getById(first);
        assertThrows(IllegalArgumentException.class, () -> channels.add(binding("local-B", "shared")));
        assertThrows(IllegalArgumentException.class, () -> channels.add(binding("shared", null)));
        assertEquals(List.of(before), channels.listByPlatformId(upper));

        var another = binding("local-C", "shared");
        another.setPlatformId(other);
        var second = channels.add(another);
        assertEquals(first, channels.getByPlatformAndCascadeChannelId(upper, "shared").getId());
        assertEquals(second, channels.getByPlatformAndCascadeChannelId(other, "shared").getId());
    }

    @Test
    void batchConflictsRollBackAndExistingLocalIsSkipped() {
        var id = channels.add(binding("local-A", "original"));
        var before = channels.getById(id);
        assertEquals(1, channels.batchBind(List.of(binding("local-A", "ignored"), binding("local-B", null))));
        assertEquals(before, channels.getById(id));
        assertEquals("local-B", channels.getByPlatformAndChannel(upper, "local-B").getCascadeChannelId());

        assertThrows(IllegalArgumentException.class, () -> channels.batchBind(List.of(
            binding("local-C", "local-D"), binding("local-D", null))));
        assertNull(channels.getByPlatformAndChannel(upper, "local-C"));
        assertThrows(IllegalArgumentException.class, () -> channels.batchBind(List.of(
            binding("local-E", "free"), binding("local-F", "original"))));
        assertNull(channels.getByPlatformAndChannel(upper, "local-E"));
        assertEquals(2, channels.listByPlatformId(upper).size());
        assertEquals(before, channels.getById(id));
    }

    @Test
    void rejectedEditKeepsRecordQueriesRoutable() {
        allowUpper();
        String gb = asset("gb-" + upper, 1);
        var first = channels.getById(channels.add(binding(gb, "local-A", "alias-A")));
        var second = channels.getById(channels.add(binding(gb, "local-B", "alias-B")));
        when(command.reserveQuerySn()).thenReturn("400010", "400011", "400012");
        assertForwarded(first, "9", "400010");
        assertEquals(1, requestCount());

        var patch = new CascadeChannelDTO();
        patch.setId(second.getId());
        patch.setCascadeChannelId("alias-A");
        patch.setEnabled(0);
        patch.setCascadeName("changed");
        assertThrows(IllegalArgumentException.class, () -> channels.update(patch));
        assertEquals(first, channels.getById(first.getId()));
        assertEquals(second, channels.getById(second.getId()));
        assertForwarded(first, "10", "400011");
        assertForwarded(second, "11", "400012");
        assertEquals(3, requestCount());
    }

    @Test
    void editUsesStoredPlatformEvenWhenRequestClaimsAnother() {
        var id = channels.add(binding("local-A", "original"));
        channels.add(binding("local-B", "taken-here"));
        var foreign = binding("local-C", "taken-there");
        foreign.setPlatformId(other);
        var foreignId = channels.add(foreign);

        var patch = new CascadeChannelDTO();
        patch.setId(id);
        patch.setPlatformId(other);
        patch.setCascadeChannelId("taken-here");
        assertThrows(IllegalArgumentException.class, () -> channels.update(patch));
        assertEquals(id, channels.getByPlatformAndCascadeChannelId(upper, "original").getId());

        patch.setCascadeChannelId("taken-there");
        assertTrue(channels.update(patch));
        assertEquals(id, channels.getByPlatformAndCascadeChannelId(upper, "taken-there").getId());
        assertEquals(foreignId, channels.getByPlatformAndCascadeChannelId(other, "taken-there").getId());
    }

    @Test
    void editingOwnAliasAndChangingToFreeAliasAreAllowed() {
        var patch = new CascadeChannelDTO();
        patch.setId(channels.add(binding("local-A", "original")));
        patch.setCascadeChannelId("original");
        patch.setCascadeName("renamed");
        assertTrue(channels.update(patch));
        assertEquals("renamed", channels.getById(patch.getId()).getCascadeName());

        patch.setCascadeChannelId(null);
        patch.setEnabled(0);
        assertTrue(channels.update(patch));
        assertEquals(0, channels.getByPlatformAndCascadeChannelId(upper, "original").getEnabled());
        assertThrows(IllegalArgumentException.class, () -> channels.add(binding("local-B", "original")));

        patch.setCascadeChannelId("free");
        assertTrue(channels.update(patch));
        assertNull(channels.getByPlatformAndCascadeChannelId(upper, "original"));
        assertEquals(patch.getId(), channels.getByPlatformAndCascadeChannelId(upper, "free").getId());
    }

    @Test
    void onvifAndOrdinaryBindingsShareAliasSpace() {
        String alias = "34020000001310000001";
        String second = "34020000001310000002";
        channels.add(binding("local-A", alias));
        String device = registeredAsset(UUID.randomUUID().toString(), 3);
        var onvif = binding(device, device, alias);
        assertThrows(IllegalArgumentException.class, () -> channels.add(onvif));
        onvif.setCascadeChannelId(second);
        var id = channels.add(onvif);
        assertThrows(IllegalArgumentException.class, () -> channels.add(binding("local-B", second)));

        var patch = new CascadeChannelDTO();
        patch.setId(id);
        patch.setCascadeChannelId("invalid");
        assertThrows(IllegalArgumentException.class, () -> channels.update(patch));
        assertEquals(id, channels.getByPlatformAndCascadeChannelId(upper, second).getId());
    }

    @Test
    void ambiguousLegacyAliasIsNotForwardedOrOverwritten() {
        var first = channels.add(binding("local-A", "ambiguous"));
        var second = channels.add(binding("local-B", "original"));
        assertEquals(1, jdbc.update("UPDATE tb_cascade_channel SET cascade_channel_id=? WHERE id=?", "ambiguous", second));
        var beforeA = channels.getById(first);
        var beforeB = channels.getById(second);

        allowUpper();
        query("ambiguous", "9");
        assertNull(channels.getByPlatformAndCascadeChannelId(upper, "ambiguous"));
        verifyNoInteractions(command);
        assertEquals(0, requestCount());
        assertThrows(IllegalArgumentException.class, () -> channels.add(binding("local-C", "ambiguous")));
        assertThrows(IllegalArgumentException.class, () -> channels.update(beforeA));
        assertEquals(2, channels.listByPlatformId(upper).size());
        assertEquals(beforeA, channels.getById(first));
        assertEquals(beforeB, channels.getById(second));
    }

    @Test
    void racingWritersCannotClaimTheSameAlias() throws Exception {
        var patch = new CascadeChannelDTO();
        patch.setId(channels.add(binding("local-A", "original")));
        patch.setCascadeChannelId("shared");
        var barrier = new CyclicBarrier(3);
        var pool = Executors.newFixedThreadPool(3);
        try {
            var create = pool.submit(() -> claim(barrier, () -> channels.add(binding("local-B", "shared")) != null));
            var batch = pool.submit(() -> claim(barrier, () -> channels.batchBind(List.of(binding("local-C", "shared"))) == 1));
            var edit = pool.submit(() -> claim(barrier, () -> channels.update(patch)));
            int added = create.get(15, TimeUnit.SECONDS);
            int bound = batch.get(15, TimeUnit.SECONDS);
            int edited = edit.get(15, TimeUnit.SECONDS);
            assertEquals(1, added + bound + edited);
            var winner = channels.getByPlatformAndCascadeChannelId(upper, "shared");
            assertEquals(edited == 1 ? "local-A" : added == 1 ? "local-B" : "local-C", winner.getLocalChannelId());
            assertEquals(1 + added + bound, channels.listByPlatformId(upper).size());
            assertEquals(edited == 1 ? "shared" : "original", channels.getById(patch.getId()).getCascadeChannelId());
        } finally {
            pool.shutdownNow();
            assertTrue(pool.awaitTermination(15, TimeUnit.SECONDS));
        }
    }

    private int claim(CyclicBarrier barrier, BooleanSupplier write) throws Exception {
        barrier.await(5, TimeUnit.SECONDS);
        try {
            assertTrue(write.getAsBoolean());
            return 1;
        } catch (IllegalArgumentException conflict) {
            return 0;
        }
    }

    private CascadeChannelDTO binding(String local, String alias) {
        return binding("", local, alias);
    }

    private CascadeChannelDTO binding(String device, String local, String alias) {
        var dto = new CascadeChannelDTO();
        dto.setPlatformId(upper);
        dto.setLocalDeviceId(device);
        dto.setLocalChannelId(local);
        dto.setCascadeChannelId(alias);
        return dto;
    }

    private void query(String alias, String sn) {
        query(alias, sn, List.of());
    }

    private io.github.lunasaw.gb28181.common.entity.response.DeviceRecord query(String alias, String sn, List<CascadeArchiveSource> sources) {
        var query = new DeviceRecordQuery();
        query.setDeviceId(alias);
        query.setSn(sn);
        query.setStartTime("2026-12-12T01:00:00");
        query.setEndTime("2026-12-12T02:00:00");
        return new CascadeQueryHandler(channels, upperPlatforms, records, command, sources).onRecordInfoQuery(upper, query);
    }

    private void assertForwarded(CascadeChannelDTO expected, String superiorSn, String localSn) {
        query(expected.getCascadeChannelId(), superiorSn);
        verify(command).sendQuery(expected.getLocalDeviceId(), expected.getLocalChannelId(),
            "2026-12-12T01:00:00", "2026-12-12T02:00:00", localSn);
        var pending = records.findPendingBySn(expected.getLocalDeviceId(), localSn);
        assertNotNull(pending);
        assertEquals(CascadeConstant.RecordReqStatus.PENDING, pending.getStatus());
        assertEquals(upper, pending.getPlatformId());
        assertEquals(superiorSn, pending.getSuperiorSn());
        assertEquals(expected.getCascadeChannelId(), pending.getCascadeChannelId());
        assertEquals(expected.getLocalChannelId(), pending.getLocalChannelId());
    }

    private int requestCount() {
        return jdbc.queryForObject("SELECT COUNT(*) FROM tb_cascade_record_request WHERE platform_id=?", Integer.class, upper);
    }
}
