package io.github.lunasaw.voglander.manager.manager;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.tuple;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.Mockito.doThrow;

import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.aop.support.AopUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.cache.Cache;
import org.springframework.cache.CacheManager;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import io.github.lunasaw.voglander.BaseTest;
import io.github.lunasaw.voglander.manager.cache.DeviceChannelCacheKey;
import io.github.lunasaw.voglander.manager.domaon.dto.DeviceChannelDTO;
import io.github.lunasaw.voglander.manager.service.DeviceChannelService;
import io.github.lunasaw.voglander.repository.cache.redis.RedisCache;
import io.github.lunasaw.voglander.support.UniqueKeyFactory;

/** #376 R3：关闭测试自带的事务，避免它掩盖目录批次自身的提交和回滚边界。 */
@EnabledIfSystemProperty(named = "voglander.test.mock-redis", matches = "false")
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class CatalogBatchTransactionTest extends BaseTest {
    private static final LocalDateTime SEEN = LocalDateTime.of(2026, 12, 10, 10, 0);
    private static final LocalDateTime NEXT = SEEN.plusSeconds(1);

    @Autowired private DeviceChannelManager manager;
    @MockitoSpyBean private DeviceChannelService service;
    @Autowired private TransactionTemplate transactions;
    @Autowired private JdbcTemplate db;
    @Autowired private RedisCache redis;
    @Autowired private CacheManager caches;

    private final String device = UniqueKeyFactory.deviceId();
    private final String existing = UniqueKeyFactory.channelId();
    private final String added = UniqueKeyFactory.channelId();
    private final String trigger = "reject_catalog_" + UUID.randomUUID().toString().replace("-", "");
    private final String lockKey = "DCS_LOCK_device:channel:lock:" + device;
    private final String listKey = DeviceChannelCacheKey.byDevice(device);
    private Cache lists;

    @BeforeEach
    void seed() {
        assertThat(AopUtils.isAopProxy(manager)).isTrue();
        assertThat(AopUtils.isAopProxy(service)).isTrue();
        assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
        assertThat(manager.batchUpsertWithStatus(device, List.of(channel(existing, "seed", 1, SEEN)))).isOne();
        assertThat(redis.hasKey(lockKey)).isFalse();
        lists = caches.getCache(DeviceChannelCacheKey.LIST_CACHE_NAME);
        lists.put(listKey, "seed");
    }

    @AfterEach
    void cleanup() {
        db.execute("DROP TRIGGER IF EXISTS " + trigger);
        db.update("DELETE FROM tb_device_channel WHERE device_id = ?", device);
        if (lists != null) lists.evict(listKey);
    }

    @Test
    void insertFailureRollsBackEarlierUpdate() {
        assertInsertFailure(this::writeBatch);
    }

    @Test
    void outerTransactionRollsBackOnInsertFailure() {
        assertInsertFailure(() -> transactions.executeWithoutResult(tx -> writeBatch()));
    }

    @Test
    void mixedBatchCommitsBothChanges() {
        assertThat(writeBatch()).isEqualTo(2);
        assertCommitted();
    }

    @Test
    void outerTransactionKeepsLockUntilCompletion() {
        transactions.executeWithoutResult(tx -> {
            assertThat(writeBatch()).isEqualTo(2);
            assertThat(redis.hasKey(lockKey)).isTrue();
            assertThat(writeBatch()).as("同一事务内再次处理该设备").isEqualTo(2);
            assertThat(lists.get(listKey, String.class)).isEqualTo("seed");
        });
        assertCommitted();
    }

    @Test
    void recoveredDuplicateDoesNotRollBackBatch() {
        /* 快照后出现同键行，模拟批量新增抛出可恢复的唯一键冲突。 */
        db.execute("""
            CREATE TRIGGER %s AFTER UPDATE ON tb_device_channel
            WHEN NEW.device_id = '%s' AND NEW.channel_id = '%s'
            BEGIN INSERT INTO tb_device_channel(device_id, channel_id, name, status)
                  VALUES (NEW.device_id, '%s', 'conflict', 0); END
            """.formatted(trigger, device, existing, added));
        doThrow(new DuplicateKeyException("catalog conflict")).when(service).saveBatch(anyCollection());
        assertThat(writeBatch()).isEqualTo(2);
        assertCommitted();
    }

    private void assertInsertFailure(Runnable write) {
        String rows = "SELECT * FROM tb_device_channel WHERE device_id = ?";
        var before = db.queryForList(rows, device);
        assertThat(before).hasSize(1);
        /* 只有先完成旧行更新，再插入指定新行，才会触发本次故障。 */
        db.execute("""
            CREATE TRIGGER %s BEFORE INSERT ON tb_device_channel
            WHEN NEW.device_id = '%s' AND NEW.channel_id = '%s'
              AND EXISTS (SELECT 1 FROM tb_device_channel WHERE device_id = NEW.device_id
                          AND channel_id = '%s' AND name = 'altered' AND status = 0)
            BEGIN SELECT RAISE(ABORT, 'catalog insert rejected'); END
            """.formatted(trigger, device, added, existing));
        assertThatThrownBy(write::run).isInstanceOf(RuntimeException.class)
            .rootCause().hasMessageContaining("catalog insert rejected");
        assertThat(redis.hasKey(lockKey)).isFalse();
        assertThat(lists.get(listKey, String.class)).isEqualTo("seed");
        assertThat(db.queryForList(rows, device)).isEqualTo(before);
        assertThat(readChannels()).extracting(DeviceChannelDTO::getChannelId, DeviceChannelDTO::getName,
            DeviceChannelDTO::getStatus, DeviceChannelDTO::getLastSeenTime, DeviceChannelDTO::getStatusSource)
            .containsExactly(tuple(existing, "seed", 1, SEEN, "CATALOG"));
    }

    private void assertCommitted() {
        assertThat(redis.hasKey(lockKey)).isFalse();
        assertThat(lists.get(listKey)).isNull();
        assertThat(db.queryForObject("SELECT count(*) FROM tb_device_channel WHERE device_id = ?",
            Integer.class, device)).isEqualTo(2);
        assertThat(readChannels()).extracting(DeviceChannelDTO::getChannelId, DeviceChannelDTO::getName,
            DeviceChannelDTO::getStatus, DeviceChannelDTO::getLastSeenTime, DeviceChannelDTO::getStatusSource)
            .containsExactlyInAnyOrder(tuple(existing, "altered", 0, NEXT, "CATALOG"),
                tuple(added, "second", 1, NEXT, "CATALOG"));
    }

    private List<DeviceChannelDTO> readChannels() {
        DeviceChannelDTO query = new DeviceChannelDTO();
        query.setDeviceId(device);
        return manager.getPage(query, 1, 10).getRecords();
    }

    private int writeBatch() {
        return manager.batchUpsertWithStatus(device,
            List.of(channel(existing, "altered", 0, NEXT), channel(added, "second", 1, NEXT)));
    }

    private DeviceChannelDTO channel(String id, String name, int status, LocalDateTime seen) {
        DeviceChannelDTO dto = new DeviceChannelDTO();
        dto.setDeviceId(device);
        dto.setChannelId(id);
        dto.setName(name);
        dto.setStatus(status);
        dto.setLastSeenTime(seen);
        dto.setStatusSource("CATALOG");
        return dto;
    }
}
