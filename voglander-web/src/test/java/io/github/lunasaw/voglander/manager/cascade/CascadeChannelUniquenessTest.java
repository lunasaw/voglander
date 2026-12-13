package io.github.lunasaw.voglander.manager.cascade;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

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

import io.github.lunasaw.gb28181.common.entity.query.DeviceRecordQuery;
import io.github.lunasaw.voglander.BaseAsyncTest;
import io.github.lunasaw.voglander.common.constant.cascade.CascadeConstant;
import io.github.lunasaw.voglander.intergration.wrapper.gb28181.cascade.CascadeQueryHandler;
import io.github.lunasaw.voglander.intergration.wrapper.gb28181.cascade.CascadeRecordRequestScheduler;
import io.github.lunasaw.voglander.intergration.wrapper.gb28181.server.command.ChannelArchiveCommand;
import io.github.lunasaw.voglander.manager.domaon.dto.cascade.CascadeChannelDTO;
import io.github.lunasaw.voglander.manager.manager.CascadeChannelManager;
import io.github.lunasaw.voglander.manager.manager.CascadeRecordRequestManager;
import io.github.lunasaw.voglander.support.UniqueKeyFactory;

/** #360：使用独立事务，验证提交后的真实映射和录像请求。 */
class CascadeChannelUniquenessTest extends BaseAsyncTest {

    @Autowired private CascadeChannelManager channels;
    @Autowired private CascadeRecordRequestManager records;
    @Autowired private JdbcTemplate jdbc;
    /* 超时清理由独立任务负责，避免它在转发和 PENDING 回读之间运行。 */
    @MockitoBean private CascadeRecordRequestScheduler timeoutScheduler;

    private final String upper = UniqueKeyFactory.deviceId();
    private final String other = UniqueKeyFactory.deviceId();
    private final ChannelArchiveCommand command = mock(ChannelArchiveCommand.class);

    @AfterEach
    void cleanup() {
        jdbc.update("DELETE FROM tb_cascade_record_request WHERE platform_id IN (?, ?)", upper, other);
        jdbc.update("DELETE FROM tb_cascade_channel WHERE platform_id IN (?, ?)", upper, other);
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
        var first = channels.getById(channels.add(binding("local-A", "alias-A")));
        var second = channels.getById(channels.add(binding("local-B", "alias-B")));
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
        var onvif = binding("onvif-" + UUID.randomUUID(), alias);
        onvif.setLocalDeviceId(onvif.getLocalChannelId());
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
        var dto = new CascadeChannelDTO();
        dto.setPlatformId(upper);
        dto.setLocalDeviceId(UniqueKeyFactory.deviceId());
        dto.setLocalChannelId(local);
        dto.setCascadeChannelId(alias);
        return dto;
    }

    private void query(String alias, String sn) {
        var query = new DeviceRecordQuery();
        query.setDeviceId(alias);
        query.setSn(sn);
        query.setStartTime("2026-12-12T01:00:00");
        query.setEndTime("2026-12-12T02:00:00");
        new CascadeQueryHandler(channels, null, records, command, null, List.of()).onRecordInfoQuery(upper, query);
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
