package io.github.lunasaw.voglander.service.stream;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyDouble;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.util.ReflectionTestUtils.setField;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.cache.Cache;
import org.springframework.cache.concurrent.ConcurrentMapCacheManager;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ZSetOperations;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.transaction.annotation.AnnotationTransactionAttributeSource;
import org.springframework.transaction.interceptor.TransactionInterceptor;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.extension.spring.MybatisSqlSessionFactoryBean;
import com.luna.common.dto.ResultDTOUtils;
import com.luna.common.dto.constant.ResultCode;

import io.github.lunasaw.voglander.intergration.wrapper.zlm.service.PushProxyZlmWrapperService;
import io.github.lunasaw.voglander.intergration.wrapper.zlm.service.dto.PushProxyState;
import io.github.lunasaw.voglander.manager.assembler.PushProxyAssembler;
import io.github.lunasaw.voglander.manager.cache.DelayedCacheEviction;
import io.github.lunasaw.voglander.manager.domaon.dto.MediaNodeDTO;
import io.github.lunasaw.voglander.manager.domaon.dto.PushProxyDTO;
import io.github.lunasaw.voglander.manager.manager.MediaNodeManager;
import io.github.lunasaw.voglander.manager.manager.PushProxyManager;
import io.github.lunasaw.voglander.manager.service.impl.PushProxyServiceImpl;
import io.github.lunasaw.voglander.repository.mapper.PushProxyMapper;
import io.github.lunasaw.voglander.service.stream.impl.PushProxyBizServiceImpl;

class PushProxyStatusSyncTest {
    // Copy the original business fields verbatim, including its real create/update times.
    private static final String FIELDS = "id, create_time, update_time, app, stream, dst_url, schema, status, "
        + "online_status, proxy_key, server_id, enabled, description, extend";
    private static final String URL = "rtmp://example.invalid/target";
    private final PushProxyBizServiceImpl service = new PushProxyBizServiceImpl();
    private final MediaNodeManager nodes = mock(MediaNodeManager.class);
    private final PushProxyZlmWrapperService remote = mock(PushProxyZlmWrapperService.class);
    private JdbcTemplate db;
    private Cache cache;
    private TransactionTemplate transactions;
    private PushProxyManager manager;

    @TempDir
    Path directory;

    @BeforeEach
    void setUp() throws Exception {
        var source = new DriverManagerDataSource("jdbc:sqlite:" + directory.resolve("sync.db"));
        new ResourceDatabasePopulator(new ClassPathResource("db/voglander-sqlite.sql")).execute(source);
        var migration = new ClassPathResource("db/migration/sqlite/1.0.37-push-proxy-insert-token.sql");
        var upgrade = new ResourceDatabasePopulator(migration);
        upgrade.setSeparator("@@");
        upgrade.execute(source);
        db = new JdbcTemplate(source);
        var config = new MybatisConfiguration();
        config.setDatabaseId("sqlite");
        config.addMapper(PushProxyMapper.class);
        var factory = new MybatisSqlSessionFactoryBean();
        factory.setDataSource(source);
        factory.setConfiguration(config);
        factory.setMapperLocations(new ClassPathResource("mapper/PushProxyMapper.xml"));
        var storage = new PushProxyServiceImpl();
        setField(storage, "baseMapper", new SqlSessionTemplate(factory.getObject()).getMapper(PushProxyMapper.class));
        var caches = new ConcurrentMapCacheManager("pushProxy");
        cache = caches.getCache("pushProxy");
        var target = new PushProxyManager();
        setField(target, "pushProxyService", storage);
        setField(target, "pushProxyAssembler", new PushProxyAssembler());
        setField(target, "cacheManager", caches);
        var txManager = new DataSourceTransactionManager(source);
        transactions = new TransactionTemplate(txManager);
        var proxy = new ProxyFactory(target);
        var advice = new TransactionInterceptor();
        advice.setTransactionManager(txManager);
        advice.setTransactionAttributeSource(new AnnotationTransactionAttributeSource());
        proxy.addAdvice(advice);
        manager = (PushProxyManager) proxy.getProxy();
        setField(service, "pushProxyManager", manager);
        setField(service, "mediaNodeManager", nodes);
        setField(service, "zlmWrapperService", remote);

        db.update("INSERT INTO tb_media_node(id, server_id, host, secret) VALUES (7, 'media', 'http://127.0.0.1:1', 'temporary')");
        when(nodes.getMediaNodeDTOByEntity(any())).thenAnswer(call -> db.queryForObject(
            "SELECT id, server_id, host, secret, enabled FROM tb_media_node WHERE id=7",
            (rs, idx) -> {
                var node = new MediaNodeDTO();
                node.setId(rs.getLong("id"));
                node.setServerId(rs.getString("server_id"));
                node.setHost(rs.getString("host"));
                node.setSecret(rs.getString("secret"));
                node.setEnabled(rs.getBoolean("enabled"));
                return node;
            }));
        insert(1, 0, 1, 1);
        insert(2, 1, 0, 1);
    }

    @Test
    void confirmsOnlineAndOfflineAndEvictsBothKeysOnlyOnChange() {
        when(remote.getPushProxyOnline(any())).thenAnswer(call -> {
            assertFalse(TransactionSynchronizationManager.isActualTransactionActive());
            assertEquals(new PushProxyState("http://127.0.0.1:1", "temporary", "proxy-1", "live",
                "stream-1", "__defaultVhost__", URL), call.getArgument(0));
            assertWarm(1);
            return ResultDTOUtils.success(true);
        });
        assertTrue(service.syncPushProxyOnlineStatus(1L));
        assertEquals(1, readStatus(1));
        assertCold(1);
        assertEquals(1, readStatus(2));
        assertWarm(2);

        warm(1);
        doReturn(ResultDTOUtils.success(true)).when(remote).getPushProxyOnline(any());
        assertTrue(service.syncPushProxyOnlineStatus(1L));
        assertWarm(1);
        var filter = new PushProxyDTO();
        filter.setApp("live");
        filter.setStream("stream-1");
        doReturn(ResultDTOUtils.success(false)).when(remote).getPushProxyOnline(any());
        assertTrue(service.syncPushProxyOnlineStatus(filter));
        assertEquals(0, readStatus(1));
        assertCold(1);
    }

    @Test
    void refusesSameTimeSameIdReplacementBeforeWrite() {
        when(remote.getPushProxyOnline(any())).thenAnswer(call -> {
            recreateIdentically(1);
            return ResultDTOUtils.success(true);
        });
        boolean confirmed = service.syncPushProxyOnlineStatus(1L);
        assertAll(() -> assertFalse(confirmed), () -> assertEquals(0, readStatus(1)),
            () -> assertWarm(1), () -> assertEquals(1, readStatus(2)), () -> assertWarm(2));
    }

    @Test
    void refusesToCountUnchangedSameTimeSameIdReplacement() {
        db.update("UPDATE tb_push_proxy SET online_status=1 WHERE id=1");
        insert(3, 1, 1, 1);
        when(remote.getPushProxyOnline(any())).thenAnswer(call -> {
            if ("proxy-1".equals(call.<PushProxyState>getArgument(0).proxyKey())) {
                recreateIdentically(1);
            }
            return ResultDTOUtils.success(true);
        });
        int confirmed = service.syncAllEnabledPushProxyStatus();
        assertAll(() -> assertEquals(1, confirmed), () -> assertEquals(1, readStatus(1)),
            () -> assertEquals(1, readStatus(3)), () -> assertWarm(1), () -> assertWarm(3));
    }

    @Test
    void refusesWhenOriginalFilterBecomesAmbiguousOrNodeChanges() {
        var filter = new PushProxyDTO();
        filter.setOnlineStatus(0);
        when(remote.getPushProxyOnline(any())).thenAnswer(call -> {
            insert(3, 0, 1, 1);
            return ResultDTOUtils.success(true);
        });
        assertFalse(service.syncPushProxyOnlineStatus(filter));
        assertEquals(List.of(0, 1, 0), db.queryForList("SELECT online_status FROM tb_push_proxy ORDER BY id", Integer.class));
        assertWarm(1);
        assertWarm(3);

        doAnswer(call -> {
            db.update("UPDATE tb_media_node SET host='http://127.0.0.1:2' WHERE id=7");
            return ResultDTOUtils.success(true);
        }).when(remote).getPushProxyOnline(any());
        assertFalse(service.syncPushProxyOnlineStatus(1L));
        assertEquals(0, readStatus(1));
        assertWarm(1);
    }

    @Test
    void refusesIncomingTransactionEmptyInputAndUnconfirmedRemoteData() {
        transactions.executeWithoutResult(status -> {
            assertFalse(service.syncPushProxyOnlineStatus(1L));
            assertEquals(0, service.syncAllEnabledPushProxyStatus());
        });
        assertThrows(IllegalArgumentException.class, () -> service.syncPushProxyOnlineStatus((Long)null));
        assertThrows(IllegalArgumentException.class, () -> service.syncPushProxyOnlineStatus((PushProxyDTO)null));
        assertFalse(service.syncPushProxyOnlineStatus(new PushProxyDTO()));
        assertFalse(service.syncPushProxyOnlineStatus(99L));
        verifyNoInteractions(remote);
        when(remote.getPushProxyOnline(any())).thenReturn(null,
            ResultDTOUtils.failure(ResultCode.ERROR_SYSTEM_EXCEPTION, "unknown", true));
        assertFalse(service.syncPushProxyOnlineStatus(1L));
        assertFalse(service.syncPushProxyOnlineStatus(1L));
        assertEquals(0, readStatus(1));
        assertWarm(1);
    }

    @Test
    void batchCountsOnlyEnabledActiveAndConfirmedRows() {
        insert(3, 0, 1, 0);
        insert(4, 0, 1, 1);
        insert(5, 1, 1, 1);
        when(remote.getPushProxyOnline(any())).thenAnswer(call -> switch (call.<PushProxyState>getArgument(0).proxyKey()) {
            case "proxy-1" -> throw new IllegalStateException("unconfirmed");
            case "proxy-4", "proxy-5" -> ResultDTOUtils.success(true);
            default -> throw new AssertionError("Unexpected proxy selected");
        });
        assertEquals(2, service.syncAllEnabledPushProxyStatus());
        assertEquals(List.of(0, 1, 0, 1, 1),
            db.queryForList("SELECT online_status FROM tb_push_proxy ORDER BY id", Integer.class));
        for (long id : List.of(1L, 2L, 3L, 5L)) {
            assertWarm(id);
        }
        assertCold(4);
    }

    @Test
    void preservesConcurrentOnlineStatusAndRejectsDuplicateNodeKey() {
        when(remote.getPushProxyOnline(any())).thenAnswer(call -> {
            db.update("UPDATE tb_push_proxy SET online_status=1 WHERE id=1");
            return ResultDTOUtils.success(false);
        });
        assertFalse(service.syncPushProxyOnlineStatus(1L));
        assertEquals(1, readStatus(1));
        assertWarm(1);

        doAnswer(call -> {
            db.update("UPDATE tb_push_proxy SET proxy_key='proxy-1' WHERE id=2");
            return ResultDTOUtils.success(false);
        }).when(remote).getPushProxyOnline(any());
        assertFalse(service.syncPushProxyOnlineStatus(1L));
        assertEquals(1, readStatus(1));
        assertEquals(1, readStatus(2));
        assertWarm(1);
        assertWarm(2);
    }

    @Test
    @SuppressWarnings("unchecked")
    void keepsBothCacheKeysUntilCommitAndDoesNotEvictAfterRollback() {
        var delayQueue = mock(StringRedisTemplate.class);
        ZSetOperations<String, String> scores = mock(ZSetOperations.class);
        when(delayQueue.opsForZSet()).thenReturn(scores);
        setField(manager, "stringRedisTemplate", delayQueue);
        var condition = new PushProxyDTO();
        condition.setId(1L);
        var before = manager.findSyncTarget(condition);
        condition.setId(2L);
        before.proxy().setId(2L);
        assertEquals(1L, before.proxy().getId());
        transactions.executeWithoutResult(status -> {
            assertTrue(manager.confirmOnlineStatus(before, 7L, "http://127.0.0.1:1", "temporary", true));
            assertEquals(1, readStatus(1));
            assertWarm(1);
            verifyNoInteractions(delayQueue, scores);
            status.setRollbackOnly();
        });
        assertEquals(0, readStatus(1));
        assertWarm(1);
        verifyNoInteractions(delayQueue, scores);

        transactions.executeWithoutResult(status -> {
            assertTrue(manager.confirmOnlineStatus(before, 7L, "http://127.0.0.1:1", "temporary", true));
            assertWarm(1);
            verifyNoInteractions(delayQueue, scores);
        });
        assertEquals(1, readStatus(1));
        assertCold(1);
        assertWarm(2);
        verify(scores, org.mockito.Mockito.times(2)).add(eq(DelayedCacheEviction.EVICT_QUEUE_KEY), anyString(), anyDouble());
    }

    private void recreateIdentically(long id) {
        String originalToken = db.queryForObject("SELECT insert_token FROM tb_push_proxy WHERE id=?", String.class, id);
        Map<String, Object> before = db.queryForMap("SELECT " + FIELDS + " FROM tb_push_proxy WHERE id=?", id);
        db.execute("CREATE TABLE original_proxy AS SELECT " + FIELDS + " FROM tb_push_proxy WHERE id=" + id);
        assertEquals(1, db.update("DELETE FROM tb_push_proxy WHERE id=?", id));
        assertTrue(db.update("INSERT INTO tb_push_proxy (" + FIELDS + ") SELECT " + FIELDS + " FROM original_proxy") > 0);
        assertNotEquals(originalToken, db.queryForObject("SELECT insert_token FROM tb_push_proxy WHERE id=?", String.class, id));
        assertEquals(before, db.queryForMap("SELECT " + FIELDS + " FROM tb_push_proxy WHERE id=?", id));
        warm(id);
    }

    private void insert(long id, int online, int status, int enabled) {
        db.update("""
            INSERT INTO tb_push_proxy(id, app, stream, dst_url, proxy_key, server_id, online_status, status, enabled)
            VALUES (?, 'live', ?, ?, ?, 'media', ?, ?, ?)
            """, id, "stream-" + id, URL, "proxy-" + id, online, status, enabled);
        warm(id);
    }

    private int readStatus(long id) {
        return db.queryForObject("SELECT online_status FROM tb_push_proxy WHERE id=?", Integer.class, id);
    }

    private void warm(long id) {
        cache.put(id, "cached");
        cache.put("key:proxy-" + id, "cached");
    }

    private void assertWarm(long id) {
        assertEquals("cached", cache.get(id, String.class));
        assertEquals("cached", cache.get("key:proxy-" + id, String.class));
    }

    private void assertCold(long id) {
        assertNull(cache.get(id));
        assertNull(cache.get("key:proxy-" + id));
    }
}
