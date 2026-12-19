package io.github.lunasaw.voglander.manager.manager;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;
import static org.springframework.test.util.ReflectionTestUtils.setField;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import javax.sql.DataSource;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.MybatisSqlSessionFactoryBuilder;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.luna.common.dto.ResultDTOUtils;
import io.github.lunasaw.voglander.common.event.StreamOfflineEvent;
import io.github.lunasaw.voglander.common.event.StreamReadyEvent;
import io.github.lunasaw.voglander.common.exception.ServiceException;
import io.github.lunasaw.voglander.common.exception.ServiceExceptionEnum;
import io.github.lunasaw.voglander.intergration.wrapper.zlm.impl.VoglanderZlmHookServiceImpl;
import io.github.lunasaw.voglander.intergration.wrapper.zlm.service.StreamProxyZlmWrapperService;
import io.github.lunasaw.voglander.intergration.wrapper.zlm.service.dto.MediaOnlineRequest;
import io.github.lunasaw.voglander.manager.assembler.StreamProxyAssembler;
import io.github.lunasaw.voglander.manager.cache.DelayedCacheEviction;
import io.github.lunasaw.voglander.manager.domaon.dto.MediaNodeDTO;
import io.github.lunasaw.voglander.manager.domaon.dto.StreamProxyDTO;
import io.github.lunasaw.voglander.service.stream.StreamProxyRemoval;
import io.github.lunasaw.voglander.manager.service.impl.StreamProxyServiceImpl;
import io.github.lunasaw.voglander.repository.config.MybatisPlusConfig;
import io.github.lunasaw.voglander.repository.config.RedisConfig;
import io.github.lunasaw.voglander.repository.mapper.StreamProxyMapper;
import io.github.lunasaw.voglander.service.stream.impl.StreamProxyBizServiceImpl;
import io.github.lunasaw.voglander.web.api.zlm.StreamProxyController;
import io.github.lunasaw.voglander.web.api.zlm.assembler.StreamProxyWebAssembler;
import io.github.lunasaw.voglander.web.api.zlm.req.StreamProxyUpdateReq;
import io.github.lunasaw.voglander.web.exception.GlobalExceptionHandler;
import io.github.lunasaw.voglander.intergration.wrapper.zlm.service.dto.StreamProxyDeleteRequest;
import io.github.lunasaw.zlm.entity.MediaOnlineStatus;
import io.github.lunasaw.zlm.entity.StreamKey;
import io.github.lunasaw.zlm.hook.param.OnStreamChangedHookParam;
import lombok.extern.slf4j.Slf4j;
import org.apache.ibatis.mapping.Environment;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;
import org.mybatis.spring.SqlSessionTemplate;
import org.mybatis.spring.transaction.SpringManagedTransactionFactory;
import org.springframework.cache.Cache;
import org.springframework.cache.CacheManager;
import org.springframework.cache.concurrent.ConcurrentMapCacheManager;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DelegatingDataSource;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.support.TransactionTemplate;

@Slf4j
class StreamProxySqlTest {
    @TempDir
    Path directory;

    private static final LocalDateTime CREATED = LocalDateTime.of(2025, 3, 4, 5, 6, 7);
    private static final String RAW = "  legacy raw  ";
    private final StreamProxyManager manager = new StreamProxyManager();
    private final StreamProxyAssembler assembler = new StreamProxyAssembler();
    private final StreamProxyController controller = new StreamProxyController();
    private final ConcurrentMapCacheManager caches = new ConcurrentMapCacheManager("streamProxy");
    private final List<String> sql = new ArrayList<>();
    private JdbcTemplate db;
    private TransactionTemplate transactions;

    @BeforeEach
    void setup() {
        initialize(new DriverManagerDataSource("jdbc:sqlite:" + directory.resolve("proxy.db")));
        db.execute("""
            CREATE TABLE tb_stream_proxy(id INTEGER PRIMARY KEY, create_time DATETIME, update_time DATETIME,
                app TEXT NOT NULL, stream TEXT NOT NULL, url TEXT NOT NULL, status INTEGER, online_status INTEGER,
                proxy_key TEXT, server_id TEXT, enabled INTEGER, description TEXT, extend TEXT, UNIQUE(app, stream))
            """);
        var migration = new org.springframework.jdbc.datasource.init.ResourceDatabasePopulator(
            new org.springframework.core.io.ClassPathResource("db/migration/sqlite/1.0.36-stream-proxy-lifecycle.sql"));
        migration.setSeparator("@@");
        migration.execute(db.getDataSource());
    }

    void initialize(DataSource source) {
        db = new JdbcTemplate(source);
        // 事务和 MyBatis 必须使用同一个包装实例，独立 JDBC 连接用于核对提交结果。
        DataSource recorded = recording(source);
        transactions = new TransactionTemplate(new DataSourceTransactionManager(recorded));
        var cfg = new MybatisConfiguration(new Environment("proxy", new SpringManagedTransactionFactory(), recorded));
        var plugins = new MybatisPlusConfig();
        setField(plugins, "dataSource", source);
        cfg.addInterceptor(plugins.mybatisPlusInterceptor());
        try {
            cfg.setDatabaseId(plugins.databaseIdProvider().getDatabaseId(source));
        } catch (SQLException ex) {
            throw new IllegalStateException(ex);
        }
        cfg.addMapper(StreamProxyMapper.class);
        var session = new SqlSessionTemplate(new MybatisSqlSessionFactoryBuilder().build(cfg));
        var service = new StreamProxyServiceImpl();
        setField(service, "baseMapper", session.getMapper(StreamProxyMapper.class));
        setField(manager, "streamProxyService", transactional(service));
        setField(manager, "streamProxyAssembler", assembler);
        setField(manager, "cacheManager", caches);
        setField(controller, "streamProxyManager", manager);
        setField(controller, "streamProxyWebAssembler", new StreamProxyWebAssembler());
        deletionFixture();
    }

    private Object transactional(Object target) {
        var advice = new org.springframework.transaction.interceptor.TransactionInterceptor();
        advice.setTransactionManager(transactions.getTransactionManager());
        advice.setTransactionAttributeSource(
            new org.springframework.transaction.annotation.AnnotationTransactionAttributeSource());
        var proxy = new org.springframework.aop.framework.ProxyFactory(target);
        proxy.addAdvice(advice);
        return proxy.getProxy();
    }

    private final StreamProxyZlmWrapperService remote = mock(StreamProxyZlmWrapperService.class);
    private final MediaNodeManager nodes = mock(MediaNodeManager.class);

    private final StreamProxyBizServiceImpl lifecycle = new StreamProxyBizServiceImpl();

    private void deletionFixture() {
        var node = new MediaNodeDTO();
        node.setEnabled(true);
        node.setHost("http://node.invalid");
        when(nodes.getDTOByServerId("node")).thenReturn(node);
        when(remote.confirmsProxyAbsent(any())).thenReturn(true);
        var service = lifecycle;
        setField(service, "streamProxyManager", transactional(manager));
        setField(service, "mediaNodeManager", nodes);
        setField(service, "zlmWrapperService", remote);
        setField(controller, "streamProxyBizService", service);
        setField(controller, "streamProxyRemoval", service);
    }

    private static StreamKey.StringDelFlag deletionFlag(String value) {
        var flag = new StreamKey.StringDelFlag();
        flag.setFlag(value);
        return flag;
    }

    @Test
    void deletionTimeoutRetainsDataAndAllowsRetryOnAllRoutes() throws Exception {
        var mvc = MockMvcBuilders.standaloneSetup(controller).setControllerAdvice(new GlobalExceptionHandler()).build();
        var mapper = new ObjectMapper();
        for (String name : List.of("deleteOne", "deleteBatch", "deleteStreamProxy")) {
            seed(1, 1, "node", RAW);
            db.update("UPDATE tb_stream_proxy SET online_status=1 WHERE id=1");
            var cache = caches.getCache("streamProxy");
            cache.put(1L, "warm");
            cache.put("key:key1", "warm");
            var request = new StreamProxyUpdateReq();
            request.setId(1L);
            var payload = mapper.writeValueAsBytes(name.equals("deleteBatch") ? Map.of("id", 1L) : request);
            when(remote.deleteStreamProxy(any())).thenThrow(new IllegalStateException("timeout"))
                .thenReturn(ResultDTOUtils.success(deletionFlag("false")));
            String path = "/api/v1/proxy/" + name;
            mvc.perform(delete(path).contentType("application/json").content(payload))
                .andExpect(status().isOk()).andExpect(jsonPath("$.code").value(500))
                .andExpect(jsonPath("$.msg").value(name.equals("deleteBatch") ? "批量删除失败" : "删除失败"))
                .andExpect(jsonPath("$.data").doesNotHaveJsonPath());
            assertEquals(List.of(1), ids());
            assertNotNull(cache.get(1L));
            assertNotNull(cache.get("key:key1"));
            mvc.perform(delete(path).contentType("application/json").content(payload))
                .andExpect(status().isOk()).andExpect(jsonPath("$.code").value(0));
            assertEquals(List.of(), ids());
            assertNull(cache.get(1L));
            assertNull(cache.get("key:key1"));
            var repeat = mvc.perform(delete(path).contentType("application/json").content(payload))
                .andExpect(status().isOk()).andExpect(jsonPath("$.code").value(0));
            if (name.equals("deleteStreamProxy")) {
                repeat.andExpect(jsonPath("$.data").value(false));
            }
        }
        verify(remote, times(6)).deleteStreamProxy(any());
    }

    @Test
    void partialBatchKeepsUnconfirmedRowsAndIgnoresUnmatchedRows() {
        for (int id = 1; id <= 6; id++) {
            seed(id, id == 6 ? 0 : 1, id == 4 ? "missing" : "node", RAW);
        }
        db.update("UPDATE tb_stream_proxy SET proxy_key=NULL WHERE id IN (2,3)");
        db.update("UPDATE tb_stream_proxy SET online_status=1 WHERE id IN (1,3,4,5)");
        when(remote.deleteStreamProxy(any())).thenAnswer(call -> {
            StreamProxyDeleteRequest request = call.getArgument(0);
            return ResultDTOUtils.success(deletionFlag(request.getProxyKey().equals("key1") ? "true" : "unknown"));
        });
        assertFalse(controller.deleteBatch(Map.of("app", "live", "status", 0)).isSuccess());
        assertEquals(List.of(3, 4, 5, 6), ids());
        verify(remote, times(2)).deleteStreamProxy(any());
    }

    @Test
    void batchRechecksScopeBeforeStoppingTheNextTarget() {
        seed(1, 1, "node", RAW);
        seed(2, 1, "node", RAW);
        when(remote.deleteStreamProxy(any())).thenAnswer(call -> {
            StreamProxyDeleteRequest request = call.getArgument(0);
            db.update("UPDATE tb_stream_proxy SET status=1 WHERE proxy_key<>?", request.getProxyKey());
            return ResultDTOUtils.success(deletionFlag("true"));
        });
        assertFalse(controller.deleteBatch(Map.of("status", 0)).isSuccess());
        assertEquals(1, ids().size());
        assertEquals(1, db.queryForObject("SELECT status FROM tb_stream_proxy", Integer.class));
        verify(remote, times(1)).deleteStreamProxy(any());
    }

    @Test
    void deletionDoesNotRemoveReplacedTargetOrTrustEmptyRemoteResult() {
        seed(1, 1, "node", RAW);
        var request = new StreamProxyUpdateReq();
        request.setId(1L);
        when(remote.deleteStreamProxy(any())).thenReturn(null).thenAnswer(call -> {
            db.update("UPDATE tb_stream_proxy SET proxy_key='new-key', server_id='other' WHERE id=1");
            return ResultDTOUtils.success(deletionFlag("true"));
        });
        assertFalse(controller.deleteOne(request).isSuccess());
        assertEquals(List.of(1), ids());
        assertFalse(controller.deleteStreamProxy(request).isSuccess());
        assertEquals("new-key", manager.getById(1L).getProxyKey());
    }

    private StreamProxyDTO onlineTarget() {
        seed(1, 1, "node", RAW);
        seed(2, 1, "node", RAW);
        db.update("UPDATE tb_stream_proxy SET online_status=1 WHERE id=1");
        var filter = new StreamProxyDTO();
        filter.setId(1L);
        filter.setOnlineStatus(1);
        return filter;
    }

    @Test
    void lateConfirmationCannotDeleteSameKeyRestart() {
        var filter = onlineTarget();
        warm(1L, "key:key1");
        when(remote.deleteStreamProxy(any())).thenAnswer(call -> {
            db.update("UPDATE tb_stream_proxy SET online_status=0 WHERE id=1");
            db.update("UPDATE tb_stream_proxy SET online_status=1 WHERE id=1");
            return ResultDTOUtils.success(deletionFlag("true"));
        });
        assertAll(
            () -> assertFalse(lifecycle.removeBatch(filter)),
            () -> assertEquals(StreamProxyRemoval.Result.UNCONFIRMED, lifecycle.removeOne(filter)),
            () -> assertFalse(lifecycle.deleteStreamProxyWithTermination(filter)),
            () -> assertFalse(lifecycle.deleteStreamProxyByKeyWithTermination("key1")),
            () -> assertEquals(List.of(1, 2), ids()),
            () -> assertWarm(1L, "key:key1"),
            () -> verify(remote, times(4)).deleteStreamProxy(any()));
    }

    @Test
    void confirmedOfflineStillDeletesOnlyOriginalOnlineTarget() {
        var filter = onlineTarget();
        filter.setId(null);
        var delayed = warm(1L, "key:key1", 2L);
        when(remote.deleteStreamProxy(any())).thenAnswer(call -> {
            db.update("UPDATE tb_stream_proxy SET online_status=0 WHERE id=1");
            return ResultDTOUtils.success(deletionFlag("true"));
        });
        assertTrue(lifecycle.removeBatch(filter));
        assertEquals(1, filter.getOnlineStatus());
        assertEquals(List.of(2), ids());
        assertEvicted(delayed, 1L, "key:key1");
        assertWarm(2L);
    }

    @Test
    void sameKeyReplacementWithIdenticalValuesSurvives() {
        var filter = onlineTarget();
        when(remote.deleteStreamProxy(any())).thenAnswer(call -> {
            db.update("DELETE FROM tb_stream_proxy WHERE id=1");
            seed(1, 1, "node", RAW);
            db.update("UPDATE tb_stream_proxy SET online_status=1 WHERE id=1");
            return ResultDTOUtils.success(deletionFlag("false"));
        });
        assertFalse(lifecycle.removeBatch(filter));
        assertEquals(List.of(1, 2), ids());
    }

    @Test
    void batchSkipsNextTargetAfterSameKeyRestart() {
        var filter = onlineTarget();
        filter.setId(null);
        db.update("UPDATE tb_stream_proxy SET online_status=1 WHERE id=2");
        when(remote.deleteStreamProxy(any())).thenAnswer(call -> {
            StreamProxyDeleteRequest request = call.getArgument(0);
            for (int value : List.of(0, 1)) {
                db.update("UPDATE tb_stream_proxy SET online_status=? WHERE proxy_key<>?", value, request.getProxyKey());
            }
            return ResultDTOUtils.success(deletionFlag("true"));
        });
        assertFalse(lifecycle.removeBatch(filter));
        verify(remote).deleteStreamProxy(any());
        assertEquals(1, ids().size());
    }

    @Test
    void sameValueRegistrationInvalidatesPendingDelete() {
        var filter = onlineTarget();
        when(remote.deleteStreamProxy(any())).thenAnswer(call -> {
            manager.updateStreamProxyOnlineStatus(1L, 1, "重复上线回调");
            return ResultDTOUtils.success(deletionFlag("true"));
        });
        assertFalse(lifecycle.removeBatch(filter));
        assertEquals(List.of(1, 2), ids());
    }

    @Test
    void stopAcknowledgementStillRequiresOtherPredicates() {
        var filter = onlineTarget();
        filter.setExtend(RAW);
        when(remote.deleteStreamProxy(any())).thenAnswer(call -> {
            db.update("UPDATE tb_stream_proxy SET online_status=0, extend='changed' WHERE id=1");
            return ResultDTOUtils.success(deletionFlag("true"));
        });
        assertFalse(lifecycle.removeBatch(filter));
        assertEquals(List.of(1, 2), ids());
    }

    @Test
    void startAndSecondDeleteCannotOvertakePendingDelete() {
        var filter = onlineTarget();
        when(remote.deleteStreamProxy(any())).thenAnswer(call -> {
            assertFalse(lifecycle.startStreamProxy(1L));
            assertFalse(lifecycle.stopStreamProxy(1L));
            assertEquals(StreamProxyRemoval.Result.UNCONFIRMED, lifecycle.removeOne(filter));
            assertFalse(lifecycle.updateStreamProxyStatus(1L, 1));
            return ResultDTOUtils.success(deletionFlag("true"));
        });
        assertTrue(lifecycle.removeBatch(filter));
        verify(remote).deleteStreamProxy(any());
        verify(remote, times(2)).confirmsProxyAbsent(any());
        verifyNoMoreInteractions(remote);
        assertEquals(List.of(2), ids());
    }

    @Test
    void successfulStopWithPresentOrUnknownRemoteProxyRetainsRow() {
        var filter = onlineTarget();
        when(remote.deleteStreamProxy(any())).thenReturn(ResultDTOUtils.success(deletionFlag("true")));
        when(remote.confirmsProxyAbsent(any())).thenReturn(false)
            .thenThrow(new IllegalStateException("unavailable")).thenReturn(true);
        assertFalse(lifecycle.removeBatch(filter));
        assertEquals(List.of(1, 2), ids());
        assertEquals(StreamProxyRemoval.Result.UNCONFIRMED, lifecycle.removeOne(filter));
        assertEquals(List.of(1, 2), ids());
        assertTrue(lifecycle.deleteStreamProxyWithTermination(filter));
        assertEquals(List.of(2), ids());
    }

    @Test
    void unknownStopPreventsStartButAllowsExplicitRetry() {
        var filter = onlineTarget();
        when(remote.deleteStreamProxy(any())).thenThrow(new IllegalStateException("timeout"))
            .thenReturn(ResultDTOUtils.success(deletionFlag("false")));
        assertFalse(lifecycle.removeBatch(filter));
        assertTrue(db.queryForObject("SELECT operation_id FROM tb_stream_proxy_lifecycle WHERE proxy_id=1",
            String.class).startsWith("retry:"));
        assertFalse(lifecycle.startStreamProxy(1L));
        verify(remote, never()).addStreamProxy(any());
        assertTrue(lifecycle.deleteStreamProxyWithTermination(filter));
        assertEquals(List.of(2), ids());
        assertEquals(0, db.queryForObject("SELECT count(*) FROM tb_stream_proxy_lifecycle WHERE proxy_id=1", Integer.class));
    }

    @Test
    void generationMissingOrRemoteInsideTransactionNeverStops() {
        var filter = onlineTarget();
        transactions.executeWithoutResult(tx -> assertFalse(lifecycle.removeBatch(filter)));
        db.update("DELETE FROM tb_stream_proxy_lifecycle WHERE proxy_id=1");
        assertFalse(lifecycle.removeBatch(filter));
        assertEquals(List.of(1, 2), ids());
        verifyNoInteractions(remote);
    }

    @Test
    void lateOwnerCannotCompleteOrReleaseAnotherOperation() {
        var filter = onlineTarget();
        var first = manager.begin(manager.target(filter), true);
        assertNotNull(first);
        manager.finish(first, false);
        var second = manager.begin(manager.target(filter), true);
        assertNotNull(second);
        assertFalse(manager.removeConfirmed(first, filter));
        manager.finish(first, true);
        assertTrue(manager.stillMatchesDeletion(second, filter, false));
        assertEquals(List.of(1, 2), ids());
        manager.finish(second, false);
    }

    @Test
    void restartOwnsIntentUntilSameKeyWriteCompletes() {
        var dto = new StreamProxyDTO();
        dto.setExtendObj(extension());
        seed(1, 1, "node", assembler.dtoToDo(dto).getExtend());
        var old = manager.targetById(1L);
        var online = new MediaOnlineStatus();
        online.setOnline(false);
        when(remote.isMediaOnline(any())).thenReturn(ResultDTOUtils.success(online));
        when(remote.addStreamProxy(any())).thenAnswer(call -> {
            assertFalse(lifecycle.deleteStreamProxyWithTermination(old.row()));
            assertFalse(lifecycle.startStreamProxy(1L));
            assertFalse(org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive());
            StreamKey key = mock(StreamKey.class);
            when(key.getKey()).thenReturn("key1");
            return ResultDTOUtils.success(key);
        });
        assertTrue(lifecycle.startStreamProxy(1L));
        assertNull(manager.begin(old, true));
        var current = manager.targetById(1L);
        assertNull(current.operation());
        assertNotEquals(old.generation(), current.generation());
        assertEquals("key1", current.row().getProxyKey());
        assertTrue(lifecycle.updateStreamProxyStatus(1L, 1));
        assertEquals(1, manager.getById(1L).getStatus());
        verify(remote, times(2)).addStreamProxy(any());
        verify(remote, never()).deleteStreamProxy(any());
    }

    @Test
    void registrationAndFinalDeleteRollBackOnSecondWriteFailure() {
        var filter = onlineTarget();
        var delayed = warm(1L, "key:key1");
        var initial = manager.targetById(1L);
        db.execute("""
            CREATE TRIGGER fail_refresh BEFORE UPDATE OF generation ON tb_stream_proxy_lifecycle
            BEGIN SELECT RAISE(ABORT,'refresh failed'); END
            """);
        var change = new StreamProxyDTO();
        change.setOnlineStatus(1);
        change.setDescription("rolled back");
        assertThrows(ServiceException.class, () -> manager.updateById(1L, change));
        assertEquals("", manager.getById(1L).getDescription());
        assertEquals(initial.generation(), manager.targetById(1L).generation());
        db.execute("DROP TRIGGER fail_refresh");
        db.execute("""
            CREATE TRIGGER fail_final BEFORE DELETE ON tb_stream_proxy_lifecycle
            BEGIN SELECT RAISE(ABORT,'delete failed'); END
            """);
        when(remote.deleteStreamProxy(any())).thenReturn(ResultDTOUtils.success(deletionFlag("true")))
            .thenReturn(ResultDTOUtils.success(deletionFlag("false")));
        assertThrows(RuntimeException.class, () -> lifecycle.removeBatch(filter));
        assertNull(manager.targetById(1L).operation());
        assertEquals(List.of(1, 2), ids());
        assertWarm(1L, "key:key1");
        verifyNoInteractions(delayed);
        db.execute("DROP TRIGGER fail_final");
        assertTrue(lifecycle.removeBatch(filter));
        assertEquals(List.of(2), ids());
        assertEvicted(delayed, 1L, "key:key1");
    }

    @Test
    void ownedWritesAndDeleteNeverReadTheirOwnTriggerTable() {
        var filter = onlineTarget();
        var old = manager.begin(manager.targetById(1L), false);
        assertNotNull(old);
        var update = new StreamProxyDTO();
        update.setProxyKey("another");
        assertTrue(manager.updateOwned(old, update));
        manager.finish(old, false);
        assertEquals("another", manager.getById(1L).getProxyKey());
        when(remote.deleteStreamProxy(any())).thenReturn(ResultDTOUtils.success(deletionFlag("true")));
        assertTrue(lifecycle.removeBatch(filter));
        assertEquals(List.of(2), ids());
        var mutations = sql.stream().filter(stmt -> stmt.startsWith("UPDATE tb_stream_proxy ")
            || stmt.startsWith("DELETE FROM tb_stream_proxy ")).toList();
        assertEquals(2, mutations.size());
        assertTrue(mutations.stream().noneMatch(stmt -> stmt.contains("tb_stream_proxy_lifecycle")));
    }

    @Test
    void delayedEmptyListCannotHideRestartDuringReadback() {
        var filter = onlineTarget();
        var delayed = warm(1L, "key:key1");
        when(remote.deleteStreamProxy(any())).thenReturn(ResultDTOUtils.success(deletionFlag("true")));
        when(remote.confirmsProxyAbsent(any())).thenReturn(true, false);
        assertFalse(lifecycle.removeBatch(filter));
        assertEquals(List.of(1, 2), ids());
        assertWarm(1L, "key:key1");
        verifyNoInteractions(delayed);
        verify(remote).deleteStreamProxy(any());
        verify(remote, times(2)).confirmsProxyAbsent(any());
    }

    private OnStreamChangedHookParam callback(String node, boolean online) {
        var param = new OnStreamChangedHookParam();
        param.setApp("live");
        param.setStream("cam1");
        param.setMediaServerId(node);
        param.setRegist(online);
        return param;
    }

    private void dispatch(OnStreamChangedHookParam param) {
        var hook = new VoglanderZlmHookServiceImpl();
        setField(hook, "streamProxyManager", transactional(manager));
        List<Object> events = new ArrayList<>();
        setField(hook, "eventPublisher", (ApplicationEventPublisher) events::add);
        hook.onStreamChanged(param, null);
        assertEquals(1, events.size());
        if (param.isRegist()) {
            var event = assertInstanceOf(StreamReadyEvent.class, events.get(0));
            assertEquals(param.getMediaServerId(), event.getServerId());
            assertEquals("live", event.getApp());
            assertEquals("cam1", event.getStreamId());
        } else {
            var event = assertInstanceOf(StreamOfflineEvent.class, events.get(0));
            assertEquals(param.getMediaServerId(), event.getServerId());
            assertEquals("live", event.getApp());
            assertEquals("cam1", event.getStreamId());
            assertEquals(StreamOfflineEvent.REASON_STREAM_OFFLINE, event.getReason());
        }
    }

    private String initialExtend() {
        var dto = new StreamProxyDTO();
        dto.setExtendObj(extension());
        return assembler.persistedExtend(dto);
    }

    @Test
    void foreignOnlinePreservesOfflineOwnerAndGeneration() {
        seed(1, 1, "nodeB", initialExtend());
        var before = manager.targetById(1L);
        var delayed = warm(1L, "key:key1");
        for (String source : List.of("nodeA", "unknown", "nodeb", "nodeB ")) {
            dispatch(callback(source, true));
            assertEquals(before, manager.targetById(1L));
        }
        assertWarm(1L, "key:key1");
        verifyNoInteractions(delayed);
    }

    @Test
    void foreignOfflinePreservesOnlineOwnerAndMetadata() {
        seed(1, 1, "nodeB", initialExtend());
        db.update("UPDATE tb_stream_proxy SET online_status=1 WHERE id=1");
        var delayed = warm(1L, "key:key1");
        var before = manager.targetById(1L);
        dispatch(callback("nodeA", false));
        assertEquals(before, manager.targetById(1L));
        assertWarm(1L, "key:key1");
        verifyNoInteractions(delayed);
    }

    @Test
    void ownershipChangeAfterLookupRejectsStaleHook() {
        seed(1, 1, "nodeA", initialExtend());
        var delayed = warm(1L, "key:key1");
        var param = spy(callback("nodeA", true));
        var replacement = new ArrayList<StreamProxyManager.Target>();
        // 生成回调扩展时，另一个连接已将相同 app、stream、ID 的代理切到 B。
        doAnswer(invocation -> {
            db.update("UPDATE tb_stream_proxy SET server_id='nodeB' WHERE id=1");
            replacement.add(manager.targetById(1L));
            return "local";
        }).when(param).getVhost();
        dispatch(param);
        assertEquals(1, replacement.size());
        assertEquals("nodeB", replacement.get(0).row().getServerId());
        assertEquals(replacement.get(0), manager.targetById(1L));
        assertWarm(1L, "key:key1");
        verifyNoInteractions(delayed);
    }

    @Test
    void matchingNodeUpdatesStatusMetadataGenerationAndBothCacheKeys() {
        seed(1, 1, "nodeB", initialExtend());
        seed(2, 1, "nodeA", initialExtend());
        var other = manager.targetById(2L);
        var initial = manager.targetById(1L);
        var delayed = warm(1L, "key:key1");
        dispatch(callback("nodeB", true));
        var online = manager.targetById(1L);
        assertEquals(1, online.row().getOnlineStatus());
        assertEquals("nodeB", online.row().getServerId());
        assertNotEquals(initial.generation(), online.generation());
        assertTrue(online.row().getExtend().contains("onStreamChanged"));
        assertEquals("rtsp", online.row().getExtendObj().getSchema());
        assertEvicted(delayed, 1L, "key:key1");

        dispatch(callback("nodeB", true));
        var repeated = manager.targetById(1L);
        assertNotEquals(online.generation(), repeated.generation());
        delayed = warm(1L, "key:key1");
        dispatch(callback("nodeB", false));
        var offline = manager.targetById(1L);
        assertEquals(0, offline.row().getOnlineStatus());
        assertEquals(repeated.generation(), offline.generation());
        assertEvicted(delayed, 1L, "key:key1");
        assertEquals(other, manager.targetById(2L));
    }

    @Test
    void missingNodeOnEitherSideRetainsLegacyUpdates() {
        seed(1, 1, "nodeB", initialExtend());
        for (String blank : new String[]{null, "", " \t "}) {
            db.update("UPDATE tb_stream_proxy SET server_id='nodeB' WHERE id=1");
            assertHookRoundTrip(blank);
            db.update("UPDATE tb_stream_proxy SET server_id=? WHERE id=1", blank);
            assertHookRoundTrip("nodeA");
            assertEquals(blank, manager.getById(1L).getServerId());
        }
    }

    private void assertHookRoundTrip(String node) {
        dispatch(callback(node, true));
        assertEquals(1, manager.getById(1L).getOnlineStatus());
        dispatch(callback(node, false));
        assertEquals(0, manager.getById(1L).getOnlineStatus());
    }

    private void seed(int id, int enabled, String server, String extend) {
        db.update("""
            INSERT INTO tb_stream_proxy(id,create_time,update_time,app,stream,url,status,online_status,
                proxy_key,server_id,enabled,description,extend) VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?)
            """, id, CREATED.plusDays(id), CREATED, "live", "cam" + id, "source", 1 - enabled, 0,
            "key" + id, server, enabled, "", extend);
    }

    private StreamProxyDTO.ExtendObj extension() {
        var ext = new StreamProxyDTO.ExtendObj();
        ext.setEnableHls(false);
        ext.setRetryCount(0);
        ext.setSchema("rtsp");
        ext.setVhost("local");
        return ext;
    }

    private List<Integer> ids() {
        return db.queryForList("SELECT id FROM tb_stream_proxy ORDER BY id", Integer.class);
    }

    @Test
    void exactFieldsAndOrderedPages() {
        seed(1, 1, "", RAW);
        seed(2, 1, null, RAW);
        seed(3, 0, "node", null);
        var q = new StreamProxyDTO();
        q.setId(1L);
        q.setApp("live");
        q.setStream("cam1");
        q.setUrl("source");
        q.setProxyKey("key1");
        q.setCreateTime(CREATED.plusDays(1));
        q.setUpdateTime(CREATED);
        q.setStatus(0);
        q.setOnlineStatus(0);
        q.setServerId("");
        q.setDescription("");
        q.setExtend(RAW);
        q.setExtendObj(extension());
        assertEquals(RAW, manager.get(q).getExtend());
        assertEquals(1, manager.getPage(q, 1, 1).getTotal());
        q.setCreateTime(CREATED);
        assertNull(manager.get(q));
        q.setCreateTime(null);
        q.setUpdateTime(CREATED.plusSeconds(1));
        assertNull(manager.get(q));
        var filter = new StreamProxyDTO();
        filter.setStatus(0);
        var page = manager.getPage(filter, 2, 1);
        assertEquals(2, page.getTotal());
        assertEquals(2, page.getCurrent());
        assertEquals(2, page.getPages());
        assertEquals(1L, page.getRecords().get(0).getId());
        filter.setServerId("");
        assertEquals(1, manager.getPage(filter, 1, 10).getTotal());
        filter.setServerId("missing");
        assertTrue(manager.getPage(filter, 1, 10).getRecords().isEmpty());
        assertEquals(3L, manager.getPage(null, 1, 1).getRecords().get(0).getId());
        assertEquals(3, manager.getPage(new StreamProxyDTO(), 1, 1).getTotal());
        assertEquals(List.of(1, 2, 3), ids());
    }

    @Test
    void conditionalUpdateAndKeyPriority() {
        seed(1, 1, "", RAW);
        seed(2, 1, null, RAW);
        var cache = caches.getCache("streamProxy");
        for (Object key : List.of(1L, "key:key1", "key:new", 2L, "key:key2")) {
            cache.put(key, "before");
        }
        var q = new StreamProxyDTO();
        q.setId(1L);
        q.setServerId("");
        q.setStatus(0);
        q.setExtend(RAW.trim());
        var change = new StreamProxyDTO();
        change.setId(2L);
        change.setProxyKey("new");
        var missing = assertThrows(ServiceException.class, () -> manager.update(q, change));
        assertEquals(ServiceExceptionEnum.STREAM_PROXY_NOT_FOUND.getCode(), missing.getCode());
        assertEquals(1, sql.size());
        assertNotNull(cache.get(1L));
        q.setExtend(RAW);
        assertEquals(1L, manager.update(q, change));
        assertNull(cache.get(1L));
        assertNull(cache.get("key:key1"));
        assertNull(cache.get("key:new"));
        assertNotNull(cache.get(2L));
        assertNotNull(cache.get("key:key2"));
        assertEquals("new", manager.getById(1L).getProxyKey());
        assertEquals("key2", manager.getById(2L).getProxyKey());
        var byBusinessKey = new StreamProxyDTO();
        byBusinessKey.setApp("live");
        byBusinessKey.setStream("cam2");
        byBusinessKey.setProxyKey("new");
        assertEquals(2L, manager.update(byBusinessKey));
        byBusinessKey.setId(1L);
        byBusinessKey.setStream("renamed");
        assertEquals(1L, manager.update(byBusinessKey));
        assertEquals("renamed", manager.getById(1L).getStream());
        assertEquals("cam2", manager.getById(2L).getStream());
    }

    @Test
    void previewAndDeleteUseIdenticalConditions() {
        var q = new StreamProxyDTO();
        q.setExtendObj(extension());
        String encoded = assembler.dtoToDo(q).getExtend();
        seed(1, 1, "", RAW);
        seed(2, 1, null, RAW);
        seed(3, 1, "", encoded);
        seed(4, 0, "", RAW);
        q.setExtend(RAW);
        q.setServerId("");
        q.setStatus(0);
        q.setOnlineStatus(0);
        q.setUpdateTime(CREATED);
        q.setDescription("");
        assertTrue(manager.deleteBatch(q));
        assertEquals(2, sql.size());
        assertEquals(where(0), where(1));
        assertEquals(List.of(2, 3, 4), ids());
        assertTrue(manager.deleteBatch(q));
        assertEquals(3, sql.size());
        assertEquals(List.of(2, 3, 4), ids());
        q.setExtend(null);
        assertEquals(3L, manager.get(q).getId());
        assertTrue(manager.deleteBatch(q));
        assertEquals(List.of(2, 4), ids());
        q = new StreamProxyDTO();
        q.setId(0L);
        assertNull(manager.get(q));
        assertTrue(manager.deleteBatch(q));
        assertEquals(List.of(2, 4), ids());
        assertFalse(controller.deleteBatch(Map.of("app", "live", "extend", RAW, "status", 0)).isSuccess());
        assertEquals(List.of(2, 4), ids());
        db.update("UPDATE tb_stream_proxy SET proxy_key=NULL WHERE id=2");
        assertTrue(controller.deleteBatch(Map.of("app", "live", "extend", RAW, "status", 0)).isSuccess());
        assertEquals(List.of(4), ids());
    }

    @Test
    void invalidConditionsNeverReachSql() {
        seed(1, 1, "", RAW);
        var q = new StreamProxyDTO();
        q.setCreateTime(CREATED);
        q.setExtend(" ");
        assertThrows(IllegalArgumentException.class, () -> manager.deleteBatch(q));
        assertThrows(IllegalArgumentException.class, () -> manager.deleteBatch(null));
        assertThrows(IllegalArgumentException.class, () -> manager.update(null, q));
        assertThrows(IllegalArgumentException.class, () -> manager.update(q, null));
        assertThrows(IllegalArgumentException.class, () -> manager.get(null));
        assertThrows(IllegalArgumentException.class, () -> manager.getPage(null, 0, 1));
        assertThrows(IllegalArgumentException.class, () -> manager.getPage(null, 1, 1001));
        assertThrows(IllegalArgumentException.class, () -> controller.deleteBatch(Map.of()));
        assertThrows(IllegalArgumentException.class, () -> controller.deleteBatch(Map.of("unknown", 1)));
        assertThrows(IllegalArgumentException.class, () -> controller.deleteBatch(Map.of("app", "live", "unknown", 1)));
        assertTrue(sql.isEmpty());
        assertEquals(List.of(1), ids());
    }

    @Test
    void emptyUpdateCannotSelectFirstRow() {
        seed(1, 1, "", RAW);
        seed(2, 1, null, RAW);
        var q = new StreamProxyDTO();
        var change = new StreamProxyDTO();
        change.setDescription("single");
        assertThrows(IllegalArgumentException.class, () -> manager.update(q, change));
        assertThrows(IllegalArgumentException.class, () -> manager.update(q));
        assertTrue(sql.isEmpty());
        assertEquals(List.of("", ""), db.queryForList("SELECT description FROM tb_stream_proxy", String.class));
        assertNotNull(manager.get(q));
        assertTrue(sql.get(0).endsWith("limit 1"));
    }

    @Test
    void controllerRoundTripAndBatchScope() throws Exception {
        seed(1, 1, "", RAW);
        seed(2, 1, null, RAW);
        var mvc = MockMvcBuilders.standaloneSetup(controller).setControllerAdvice(new GlobalExceptionHandler()).build();
        var mapper = new ObjectMapper();
        var req = new StreamProxyUpdateReq();
        req.setDescription("edited");
        for (String path : List.of("/api/v1/proxy/update", "/api/v1/proxy/updateStreamProxy")) {
            var rejected = mvc.perform(put(path).contentType("application/json").content(mapper.writeValueAsBytes(req)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.code").value(500))
                .andExpect(jsonPath("$.msg").value("代理ID不能为空")).andReturn().getResponse();
            log.info("Proxy rejection {} {} {}", path, rejected.getStatus(),
                rejected.getContentAsString(java.nio.charset.StandardCharsets.UTF_8));
        }
        assertTrue(sql.isEmpty());
        assertEquals(List.of("", ""), db.queryForList("SELECT description FROM tb_stream_proxy", String.class));
        req.setId(2L);
        mvc.perform(put("/api/v1/proxy/update").contentType("application/json").content(mapper.writeValueAsBytes(req)))
            .andExpect(status().isOk()).andExpect(jsonPath("$.data").value(2));
        assertEquals("edited", controller.getById(2L).getData().getDescription());
        assertEquals("", controller.getById(1L).getData().getDescription());
        var page = controller.getPageWithConditions(null, 1, 1).getData();
        assertEquals(2L, page.getTotal());
        assertEquals(2L, page.getItems().get(0).getId());
        assertFalse(controller.deleteBatch(Map.of("app", "live", "description", "edited")).isSuccess());
        assertEquals(List.of(1, 2), ids());
        db.update("UPDATE tb_stream_proxy SET proxy_key=NULL WHERE id=2");
        assertTrue(controller.deleteBatch(Map.of("app", "live", "description", "edited")).isSuccess());
        assertEquals("代理不存在", controller.getById(2L).getMsg());
        assertEquals(List.of(1), ids());
    }

    private void duringProbe(boolean online, Runnable action) {
        var result = new MediaOnlineStatus();
        result.setOnline(online);
        doAnswer(call -> {
            assertFalse(org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive());
            action.run();
            return ResultDTOUtils.success(result);
        }).when(remote).isMediaOnline(any());
    }

    private void identicalReplacement(boolean online) {
        String extend = initialExtend();
        seed(1, 1, "node", extend);
        var before = manager.targetById(1L);
        var delayed = warm(1L, "key:key1");
        var replacement = new ArrayList<StreamProxyManager.Target>();
        duringProbe(online, () -> {
            db.update("DELETE FROM tb_stream_proxy WHERE id=1");
            assertTrue(ids().isEmpty());
            seed(1, 1, "node", extend);
            replacement.add(manager.targetById(1L));
        });

        boolean accepted = lifecycle.syncStreamProxyOnlineStatus(1L);
        assertEquals(1, replacement.size());
        var current = replacement.get(0);
        assertEquals(before.row(), current.row());
        assertNotEquals(before.generation(), current.generation());
        assertAll(() -> assertFalse(accepted), () -> assertEquals(current, manager.targetById(1L)),
            () -> assertWarm(1L, "key:key1"), () -> verifyNoInteractions(delayed));
    }

    @Test
    void probeRejectsIdenticalReplacementOnWrite() {
        identicalReplacement(true);
    }

    @Test
    void probeRejectsIdenticalReplacementOnNoChange() {
        identicalReplacement(false);
    }

    private List<Map<String, Object>> probeRows() {
        return db.queryForList("""
            SELECT p.*, l.generation, l.operation_id FROM tb_stream_proxy p
            LEFT JOIN tb_stream_proxy_lifecycle l ON l.proxy_id=p.id ORDER BY p.id
            """);
    }

    private void rejectChangeDuringProbe(Runnable change) {
        var rows = new ArrayList<Map<String, Object>>();
        var delayed = warm(1L, "key:key1");
        duringProbe(true, () -> {
            change.run();
            rows.addAll(probeRows());
        });
        assertFalse(lifecycle.syncStreamProxyOnlineStatus(1L));
        assertEquals(rows, probeRows());
        assertWarm(1L, "key:key1");
        verifyNoInteractions(delayed);
    }

    @Test
    void probeRejectsRebindingAndChangedInputs() {
        for (String column : List.of("server_id", "enabled", "app", "stream", "url", "proxy_key", "status",
            "schema", "vhost")) {
            seed(1, 1, "node", initialExtend());
            var before = probeRows();
            rejectChangeDuringProbe(() -> {
                if (column.equals("schema") || column.equals("vhost")) {
                    var dto = new StreamProxyDTO();
                    var ext = extension();
                    if (column.equals("schema")) {
                        ext.setSchema("rtmp");
                    } else {
                        ext.setVhost("other");
                    }
                    dto.setExtendObj(ext);
                    db.update("UPDATE tb_stream_proxy SET extend=? WHERE id=1", assembler.persistedExtend(dto));
                } else {
                    Object value = switch (column) {
                        case "enabled" -> 0;
                        case "status" -> 1;
                        default -> "other";
                    };
                    db.update("UPDATE tb_stream_proxy SET " + column + "=? WHERE id=1", value);
                }
                assertNotEquals(before, probeRows(), column);
            });
            db.update("DELETE FROM tb_stream_proxy WHERE id=1");
        }
        seed(1, 1, "node", initialExtend());
        rejectChangeDuringProbe(() -> db.update("DELETE FROM tb_stream_proxy WHERE id=1"));
        assertTrue(ids().isEmpty());
        verify(remote, times(10)).isMediaOnline(any());
    }

    @Test
    void probeRejectsPendingOperationsAndMissingGeneration() {
        seed(1, 1, "node", initialExtend());
        for (boolean deleting : List.of(true, false)) {
            var target = manager.targetById(1L);
            var pending = new ArrayList<StreamProxyManager.Operation>();
            rejectChangeDuringProbe(() -> pending.add(manager.begin(target, deleting)));
            var operation = pending.get(0);
            assertNotNull(operation);
            assertEquals(operation.id(), manager.targetById(1L).operation());
            assertFalse(lifecycle.syncStreamProxyOnlineStatus(1L));
            manager.finish(operation, deleting);
            if (deleting) {
                assertFalse(lifecycle.syncStreamProxyOnlineStatus(1L));
                var retry = manager.begin(manager.targetById(1L), true);
                assertNotNull(retry);
                manager.finish(retry, false);
            }
        }
        rejectChangeDuringProbe(() -> db.update("DELETE FROM tb_stream_proxy_lifecycle WHERE proxy_id=1"));
        assertFalse(lifecycle.syncStreamProxyOnlineStatus(1L));
        verify(remote, times(3)).isMediaOnline(any());
    }

    @Test
    void probeRejectsConcurrentRegistration() {
        seed(1, 1, "node", initialExtend());
        db.update("UPDATE tb_stream_proxy SET online_status=1 WHERE id=1");
        var before = manager.targetById(1L);
        var after = new ArrayList<StreamProxyManager.Target>();
        duringProbe(false, () -> {
            assertTrue(manager.updateStreamProxyOnlineStatus(1L, 1, "重复上线"));
            after.add(manager.targetById(1L));
            warm(1L, "key:key1");
        });
        assertFalse(lifecycle.syncStreamProxyOnlineStatus(1L));
        assertNotEquals(before.generation(), after.get(0).generation());
        assertEquals(after.get(0), manager.targetById(1L));
        assertEquals(1, manager.getById(1L).getOnlineStatus());
        assertWarm(1L, "key:key1");
    }

    @Test
    void probeRejectsConcurrentOffline() {
        seed(1, 1, "node", initialExtend());
        db.update("UPDATE tb_stream_proxy SET online_status=1 WHERE id=1");
        var before = manager.targetById(1L);
        rejectChangeDuringProbe(() -> db.update("UPDATE tb_stream_proxy SET online_status=0 WHERE id=1"));
        assertEquals(before.generation(), manager.targetById(1L).generation());
        assertEquals(0, manager.getById(1L).getOnlineStatus());
    }

    @Test
    void probePreservesManualAndBatchRules() {
        seed(1, 1, "node", initialExtend());
        seed(2, 1, "node", initialExtend());
        duringProbe(true, () -> db.update("UPDATE tb_stream_proxy SET enabled=0 WHERE id=2"));
        assertEquals(2, lifecycle.syncAllEnabledStreamProxyStatus());
        assertEquals(1, manager.getById(1L).getOnlineStatus());
        assertEquals(0, manager.getById(2L).getOnlineStatus());
        verify(remote).isMediaOnline(any());

        var manual = new StreamProxyDTO();
        manual.setId(2L);
        manual.setServerId("ignored");
        var delayed = warm(2L, "key:key2");
        assertTrue(lifecycle.syncStreamProxyOnlineStatus(manual));
        assertEquals(1, manager.getById(2L).getOnlineStatus());
        assertEvicted(delayed, 2L, "key:key2");
        var unchanged = warm(2L, "key:key2");
        var before = probeRows();
        sql.clear();
        assertTrue(lifecycle.syncStreamProxyOnlineStatus(2L));
        assertEquals(before, probeRows());
        assertTrue(sql.stream().allMatch(s -> s.startsWith("SELECT")));
        assertWarm(2L, "key:key2");
        verifyNoInteractions(unchanged);
        verify(remote, times(3)).isMediaOnline(any());
    }

    @Test
    void probeRejectsStaleWriter() {
        assertEquals("wal", db.queryForObject("PRAGMA journal_mode=WAL", String.class));
        seed(1, 1, "node", initialExtend());
        var delayed = warm(1L, "key:key1");
        var expected = manager.prepareProbe(1L);
        assertNotNull(expected);
        // SQLite 读事务不锁行。另一个连接提交后，过期快照不能升级为写事务。
        assertThrows(ServiceException.class, () -> transactions.executeWithoutResult(tx -> {
            assertFalse(lifecycle.syncStreamProxyOnlineStatus(1L));
            assertEquals(0, manager.getById(1L).getOnlineStatus());
            db.update("UPDATE tb_stream_proxy SET enabled=0 WHERE id=1");
            manager.completeProbe(expected, true);
        }));
        verifyNoInteractions(remote);
        assertEquals(0, db.queryForObject("SELECT enabled FROM tb_stream_proxy WHERE id=1", Integer.class));
        assertEquals(expected.row(), manager.getById(1L));
        assertEquals(expected.generation(), manager.targetById(1L).generation());
        assertWarm(1L, "key:key1");
        verifyNoInteractions(delayed);
    }

    private record ProbeCache(long id, Cache cache, StringRedisTemplate redis) {
        private static final String QUEUE = DelayedCacheEviction.EVICT_QUEUE_KEY;

        private String key() {
            return "key:probe-" + id;
        }

        void warm() {
            cache.put(id, "before");
            cache.put(key(), "before");
            assertUntouched();
        }

        void assertUntouched() {
            assertAll(() -> assertEquals("before", cache.get(id, String.class)),
                () -> assertEquals("before", cache.get(key(), String.class)),
                () -> assertNull(redis.opsForZSet().score(QUEUE, "streamProxy::" + id)),
                () -> assertNull(redis.opsForZSet().score(QUEUE, "streamProxy::" + key())));
        }

        void assertEvicted() {
            assertNull(cache.get(id));
            assertNull(cache.get(key()));
            assertNotNull(redis.opsForZSet().score(QUEUE, "streamProxy::" + id));
            assertNotNull(redis.opsForZSet().score(QUEUE, "streamProxy::" + key()));
        }

        void clear() {
            redis.opsForZSet().remove(QUEUE, "streamProxy::" + id, "streamProxy::" + key());
            redis.delete(List.of("streamProxy::" + id, "streamProxy::" + key()));
        }
    }

    private void withProbeCache(java.util.function.Consumer<ProbeCache> test) {
        var config = new RedisStandaloneConfiguration("127.0.0.1", Integer.getInteger("spring.data.redis.port"));
        config.setDatabase(Integer.getInteger("spring.data.redis.database", 15));
        var connection = new LettuceConnectionFactory(config);
        connection.afterPropertiesSet();
        try {
            var redis = new StringRedisTemplate(connection);
            var real = new RedisConfig().redisCacheManager(connection);
            real.afterPropertiesSet();
            setField(manager, "cacheManager", real);
            setField(manager, "stringRedisTemplate", redis);
            long id = java.util.concurrent.ThreadLocalRandom.current().nextLong(100_000_000L, 500_000_000L);
            seed(1, 1, "node", initialExtend());
            db.update("UPDATE tb_stream_proxy SET id=?, proxy_key=? WHERE id=1", id, "probe-" + id);
            var cache = new ProbeCache(id, real.getCache("streamProxy"), redis);
            try {
                test.accept(cache);
            } finally {
                cache.clear();
            }
        } finally {
            connection.destroy();
        }
    }

    @Test
    @EnabledIfSystemProperty(named = "voglander.test.mock-redis", matches = "false")
    void probeRollsBackAndEvictsRedisOnlyAfterCommit() {
        withProbeCache(cache -> {
            long id = cache.id();
            var initial = manager.prepareProbe(id);
            assertNotNull(initial);
            cache.warm();
            transactions.executeWithoutResult(tx -> {
                assertTrue(manager.completeProbe(initial, true));
                assertEquals(1, manager.getById(id).getOnlineStatus());
                cache.assertUntouched();
                tx.setRollbackOnly();
            });
            assertEquals(initial, manager.prepareProbe(id));
            cache.assertUntouched();
            transactions.executeWithoutResult(tx -> {
                assertTrue(manager.completeProbe(initial, true));
                cache.assertUntouched();
            });
            assertEquals(1, manager.getById(id).getOnlineStatus());
            assertNotEquals(initial.generation(), manager.targetById(id).generation());
            cache.assertEvicted();
        });
    }

    private void completedStopDuringProbe(boolean online) {
        withProbeCache(cache -> {
            long id = cache.id();
            var before = manager.targetById(id);
            var stopped = new ArrayList<StreamProxyManager.Target>();
            doAnswer(call -> {
                StreamProxyDeleteRequest request = call.getArgument(0);
                assertEquals(before.row().getProxyKey(), request.getProxyKey());
                assertFalse(org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive());
                assertNotNull(manager.targetById(id).operation());
                assertNull(manager.prepareProbe(id));
                return ResultDTOUtils.success(deletionFlag("true"));
            }).when(remote).deleteStreamProxy(any());
            duringProbe(online, () -> {
                assertTrue(lifecycle.stopStreamProxy(id));
                var current = manager.targetById(id);
                assertNull(current.operation());
                assertEquals(before.row(), current.row());
                stopped.add(current);
                cache.warm();
            });
            boolean accepted = lifecycle.syncStreamProxyOnlineStatus(id);
            verify(remote).deleteStreamProxy(any());
            verify(remote).isMediaOnline(any());
            assertEquals(1, stopped.size());
            var after = stopped.get(0);
            assertAll(() -> assertFalse(accepted), () -> assertNotEquals(before.generation(), after.generation()),
                () -> assertEquals(after, manager.targetById(id)), cache::assertUntouched);
        });
    }

    @Test
    @EnabledIfSystemProperty(named = "voglander.test.mock-redis", matches = "false")
    void probeRejectsCompletedStopOnWrite() {
        completedStopDuringProbe(true);
    }

    @Test
    @EnabledIfSystemProperty(named = "voglander.test.mock-redis", matches = "false")
    void probeRejectsCompletedStopOnNoChange() {
        completedStopDuringProbe(false);
    }

    @Test
    void stopDoesNotAdvanceReplacementOrAnotherOwner() {
        seed(1, 1, "node", initialExtend());
        var changed = new ArrayList<StreamProxyManager.Target>();
        doAnswer(call -> {
            assertTrue(manager.updateStreamProxyOnlineStatus(1L, 1, "并发上线"));
            changed.add(manager.targetById(1L));
            return ResultDTOUtils.success(deletionFlag("true"));
        }).when(remote).deleteStreamProxy(any());
        assertTrue(lifecycle.stopStreamProxy(1L));
        var registered = manager.targetById(1L);
        assertNotNull(changed.get(0).operation());
        assertNull(registered.operation());
        assertEquals(changed.get(0).generation(), registered.generation());
        assertEquals(changed.get(0).row(), registered.row());

        for (boolean replaced : List.of(false, true)) {
            var successor = new ArrayList<StreamProxyManager.Operation>();
            doAnswer(call -> {
                var active = manager.targetById(1L);
                if (replaced) {
                    db.update("DELETE FROM tb_stream_proxy WHERE id=1");
                    seed(1, 1, "node", initialExtend());
                } else {
                    manager.finish(new StreamProxyManager.Operation(active, active.operation()), false);
                }
                var next = manager.begin(manager.targetById(1L), false);
                assertNotNull(next);
                successor.add(next);
                return ResultDTOUtils.success(deletionFlag("true"));
            }).when(remote).deleteStreamProxy(any());
            assertTrue(lifecycle.stopStreamProxy(1L));
            var next = successor.get(0);
            var current = manager.targetById(1L);
            assertEquals(next.target().generation(), current.generation());
            assertEquals(next.target().row(), current.row());
            assertEquals(next.id(), current.operation());
            manager.finish(next, false);
        }
        verify(remote, times(3)).deleteStreamProxy(any());
    }

    @Test
    void failedAndSkippedStopPreserveGeneration() {
        seed(1, 1, "node", initialExtend());
        seed(2, 1, "missing", initialExtend());
        seed(3, 1, "disabled", initialExtend());
        seed(4, 1, null, initialExtend());
        seed(5, 1, "node", initialExtend());
        db.update("UPDATE tb_stream_proxy SET proxy_key=NULL WHERE id=5");
        var disabled = new MediaNodeDTO();
        disabled.setEnabled(false);
        when(nodes.getDTOByServerId("disabled")).thenReturn(disabled);
        var before = probeRows();
        var delayed = warm(1L, "key:key1");
        for (long id = 2; id <= 6; id++) {
            assertTrue(lifecycle.stopStreamProxy(id));
        }
        verifyNoInteractions(remote);
        assertEquals(before, probeRows());
        when(remote.deleteStreamProxy(any()))
            .thenReturn(ResultDTOUtils.failure(500, "failed", deletionFlag("false")))
            .thenThrow(new IllegalStateException("timeout"));
        assertFalse(lifecycle.stopStreamProxy(1L));
        assertEquals(before, probeRows());
        assertThrows(IllegalStateException.class, () -> lifecycle.stopStreamProxy(1L));
        assertEquals(before, probeRows());
        assertWarm(1L, "key:key1");
        verifyNoInteractions(delayed);
        verify(remote, times(2)).deleteStreamProxy(any());
    }

    @Test
    void probeRejectsConfirmedStopWhenDeleteRetainsRow() {
        seed(1, 1, "node", initialExtend());
        var before = manager.targetById(1L);
        when(remote.deleteStreamProxy(any())).thenReturn(ResultDTOUtils.success(deletionFlag("true")));
        when(remote.confirmsProxyAbsent(any())).thenReturn(false);
        var filter = new StreamProxyDTO();
        filter.setId(1L);
        rejectChangeDuringProbe(() -> assertFalse(lifecycle.removeBatch(filter)));
        var after = manager.targetById(1L);
        assertNull(after.operation());
        assertNotEquals(before.generation(), after.generation());
        assertEquals(before.row(), after.row());
        verify(remote).deleteStreamProxy(any());
    }

    @Test
    void confirmedStopRotatesWhenFinalDeletePredicateFails() {
        seed(1, 1, "node", initialExtend());
        var before = manager.targetById(1L);
        when(remote.deleteStreamProxy(any())).thenReturn(ResultDTOUtils.success(deletionFlag("false")));
        when(remote.confirmsProxyAbsent(any())).thenReturn(true).thenAnswer(call -> {
            db.update("UPDATE tb_stream_proxy SET description='keep' WHERE id=1");
            return true;
        });
        var filter = new StreamProxyDTO();
        filter.setId(1L);
        filter.setDescription("");
        assertFalse(lifecycle.removeBatch(filter));
        var after = manager.targetById(1L);
        assertNull(after.operation());
        assertNotEquals(before.generation(), after.generation());
        assertEquals("keep", after.row().getDescription());
        verify(remote, times(2)).confirmsProxyAbsent(any());
    }

    @Test
    void probeRejectsStopBeforeFailedStatusWrite() {
        seed(1, 1, "node", initialExtend());
        seed(2, 1, "node", initialExtend());
        when(remote.deleteStreamProxy(any())).thenReturn(ResultDTOUtils.success(deletionFlag("true")));
        // 远端已确认停流，本地因 app/stream 唯一约束回滚。不能再接收停流前的探测。
        for (boolean recreate : List.of(false, true)) {
            var before = manager.targetById(1L);
            var change = new StreamProxyDTO();
            change.setId(1L);
            change.setStatus(0);
            change.setApp("live");
            change.setStream("cam2");
            change.setUrl("source");
            rejectChangeDuringProbe(() -> assertThrows(ServiceException.class, () -> {
                if (recreate) {
                    lifecycle.updateStreamProxyWithRecreation(change);
                } else {
                    lifecycle.updateStreamProxyStatus(change);
                }
            }));
            var after = manager.targetById(1L);
            assertNull(after.operation());
            assertNotEquals(before.generation(), after.generation());
            assertEquals(before.row(), after.row());
        }
        verify(remote, times(2)).deleteStreamProxy(any());
    }

    @Test
    void syncTraversesPagesInOrder() {
        for (int id = 102; id > 0; id--) {
            seed(id, 1, "node" + id, null);
        }
        var nodes = mock(MediaNodeManager.class);
        var sync = new StreamProxyBizServiceImpl();
        setField(sync, "streamProxyManager", transactional(manager));
        setField(sync, "mediaNodeManager", nodes);
        assertEquals(102, sync.syncAllEnabledStreamProxyStatus());
        var keys = ArgumentCaptor.forClass(String.class);
        verify(nodes, times(102)).getDTOByServerId(keys.capture());
        assertEquals(java.util.stream.IntStream.rangeClosed(1, 102).mapToObj(i -> "node" + i).toList(), keys.getAllValues());
        // 两页各 COUNT + 列表查询，每条记录在探测前后各取一次同语句快照。
        assertEquals(208, sql.size());
        assertEquals(204, sql.stream().filter(s -> s.contains("JOIN tb_stream_proxy_lifecycle")).count());
        assertTrue(sql.get(0).contains("COUNT("));
        assertTrue(sql.get(202).contains("COUNT("));
        assertTrue(sql.get(1).contains("ORDER BY id ASC"));
        assertTrue(sql.get(203).contains("ORDER BY id ASC"));
        assertTrue(sql.stream().allMatch(text -> text.startsWith("SELECT")));
    }

    @Test
    void scheduledSyncSelectsEnabledAndWritesChangedStatusOnly() {
        var dto = new StreamProxyDTO();
        dto.setExtendObj(extension());
        String ext = assembler.dtoToDo(dto).getExtend();
        seed(5, 1, "node", ext);
        seed(4, 1, "", ext);
        seed(3, 0, "node", ext);
        seed(2, 1, null, ext);
        seed(1, 1, "node", ext);
        seed(6, 1, "missing", ext);
        db.update("UPDATE tb_stream_proxy SET online_status=1 WHERE id IN (2,3,4,5,6)");
        var sync = new StreamProxyBizServiceImpl();
        var nodes = mock(MediaNodeManager.class);
        var zlm = mock(StreamProxyZlmWrapperService.class);
        setField(sync, "streamProxyManager", transactional(manager));
        setField(sync, "mediaNodeManager", nodes);
        setField(sync, "zlmWrapperService", zlm);
        var node = new MediaNodeDTO();
        node.setEnabled(true);
        node.setHost("http://node.invalid");
        when(nodes.getDTOByServerId("node")).thenReturn(node);
        var online = new MediaOnlineStatus();
        online.setOnline(true);
        when(zlm.isMediaOnline(any())).thenReturn(ResultDTOUtils.success(online)).thenReturn(null);
        assertEquals(3, sync.syncAllEnabledStreamProxyStatus());
        var requests = ArgumentCaptor.forClass(MediaOnlineRequest.class);
        verify(zlm, times(2)).isMediaOnline(requests.capture());
        assertEquals(List.of("cam1", "cam5"), requests.getAllValues().stream().map(r -> r.getMediaReq().getStream()).toList());
        assertEquals("rtsp", requests.getValue().getMediaReq().getSchema());
        assertEquals("local", requests.getValue().getMediaReq().getVhost());
        verify(nodes, times(2)).getDTOByServerId("node");
        verify(nodes).getDTOByServerId("missing");
        verifyNoMoreInteractions(nodes, zlm);
        // 2 次分页、4 次初读（含空节点）、3 次主行锁、3 次复查、3 次状态写、1 次代次写。
        assertEquals(16, sql.size());
        assertEquals(7, sql.stream().filter(s -> s.contains("JOIN tb_stream_proxy_lifecycle")).count());
        assertEquals(3, sql.stream().filter(s -> s.startsWith("SELECT id FROM tb_stream_proxy WHERE")).count());
        assertEquals(3, sql.stream().filter(s -> s.startsWith("UPDATE tb_stream_proxy ")).count());
        assertEquals(1, sql.stream().filter(s -> s.startsWith("UPDATE tb_stream_proxy_lifecycle SET generation")).count());
        assertEquals(List.of(1, 1, 1, 1, 0, 0), db.queryForList(
            "SELECT online_status FROM tb_stream_proxy ORDER BY id", Integer.class));
    }

    private DelayedCacheEviction warm(Object... keys) {
        Cache cache = caches.getCache("streamProxy");
        for (Object key : keys) {
            cache.put(key, "before");
        }
        var delayed = mock(DelayedCacheEviction.class);
        setField(manager, "delayedEviction", delayed);
        return delayed;
    }

    private void assertWarm(Object... keys) {
        for (Object key : keys) {
            assertEquals("before", caches.getCache("streamProxy").get(key, String.class));
        }
    }

    private void assertEvicted(DelayedCacheEviction delayed, Object... keys) {
        for (Object key : keys) {
            assertNull(caches.getCache("streamProxy").get(key));
            verify(delayed).scheduleEvict("streamProxy", key.toString());
        }
        verifyNoMoreInteractions(delayed);
    }

    private StreamProxyDTO rename() {
        var dto = new StreamProxyDTO();
        dto.setId(1L);
        dto.setProxyKey("new");
        return dto;
    }

    @Test
    void rollbackKeepsCacheAndDropsQueuedWork() {
        seed(1, 1, "node", RAW);
        var delayed = warm(1L, "key:key1", "key:new");
        transactions.executeWithoutResult(tx -> {
            assertEquals(1L, manager.update(rename()));
            assertEquals("new", manager.getById(1L).getProxyKey());
            assertTrue(manager.deleteBatch(rename()));
            assertNull(manager.getById(1L));
            tx.setRollbackOnly();
        });
        assertEquals("key1", db.queryForObject("SELECT proxy_key FROM tb_stream_proxy WHERE id=1", String.class));
        assertEquals("key1", manager.getById(1L).getProxyKey());
        verifyNoInteractions(delayed);
        assertWarm(1L, "key:key1", "key:new");
    }

    @Test
    void commitEvictsOldAndNewKeysOnlyAfterWrite() {
        seed(1, 1, "node", RAW);
        var delayed = warm(1L, "key:key1", "key:new", 2L);
        transactions.executeWithoutResult(tx -> {
            assertEquals(1L, manager.update(rename()));
            assertEquals("new", manager.getById(1L).getProxyKey());
            assertWarm(1L, "key:key1", "key:new");
            verifyNoInteractions(delayed);
        });
        assertEquals("new", db.queryForObject("SELECT proxy_key FROM tb_stream_proxy WHERE id=1", String.class));
        assertEvicted(delayed, 1L, "key:key1", "key:new");
        assertWarm(2L);
    }

    @Test
    void batchEvictsOnlyCommittedRows() {
        seed(1, 1, "node", RAW);
        seed(2, 1, "node", RAW);
        seed(3, 0, "node", RAW);
        var delayed = warm(1L, "key:key1", 2L, "key:key2", 3L, "key:key3");
        var q = new StreamProxyDTO();
        q.setStatus(0);
        transactions.executeWithoutResult(tx -> {
            assertTrue(manager.deleteBatch(q));
            assertNull(manager.getById(1L));
            assertNull(manager.getById(2L));
            verifyNoInteractions(delayed);
            assertWarm(1L, "key:key1", 2L, "key:key2");
        });
        assertEquals(List.of(3), ids());
        assertEvicted(delayed, 1L, "key:key1", 2L, "key:key2");
        assertWarm(3L, "key:key3");
    }

    @Test
    void singleKeyFailureStillSchedulesEveryKey() {
        seed(1, 1, "node", RAW);
        var delayed = warm(1L, "key:key1", "key:new");
        var cache = spy(caches.getCache("streamProxy"));
        var failing = mock(CacheManager.class);
        when(failing.getCache("streamProxy")).thenReturn(cache);
        doThrow(new IllegalStateException("first eviction failed")).when(cache).evict(1L);
        setField(manager, "cacheManager", failing);
        assertEquals(1L, manager.update(rename()));
        assertEquals("new", manager.getById(1L).getProxyKey());
        assertWarm(1L);
        verify(delayed).scheduleEvict("streamProxy", "1");
        assertEvicted(delayed, "key:key1", "key:new");
    }

    @Test
    void noTargetsDoNotEvict() {
        seed(1, 1, "node", RAW);
        var delayed = warm(1L, "key:key1", 2L, "key:new");
        transactions.executeWithoutResult(tx -> {
            assertThrows(IllegalArgumentException.class, () -> manager.update(new StreamProxyDTO(), rename()));
            assertThrows(IllegalArgumentException.class, () -> manager.deleteBatch(new StreamProxyDTO()));
            assertTrue(sql.isEmpty());
            var missing = new StreamProxyDTO();
            missing.setId(2L);
            assertThrows(ServiceException.class, () -> manager.update(missing, rename()));
            assertFalse(manager.deleteOne(missing));
            assertTrue(manager.deleteBatch(missing));
        });
        assertEquals(List.of(1), ids());
        assertEquals("key1", manager.getById(1L).getProxyKey());
        verifyNoInteractions(delayed);
        assertWarm(1L, "key:key1", 2L, "key:new");
    }

    @Test
    void insertAndSingleDeleteFollowTransactionOutcome() {
        var dto = rename();
        dto.setApp("live");
        dto.setStream("cam1");
        dto.setUrl("source");
        var delayed = warm(1L, "key:new");
        transactions.executeWithoutResult(tx -> {
            assertEquals(1L, manager.add(dto));
            assertNotNull(manager.getById(1L));
            verifyNoInteractions(delayed);
            assertWarm(1L, "key:new");
        });
        assertEquals(List.of(1), ids());
        assertEvicted(delayed, 1L, "key:new");
        var deletion = warm(1L, "key:new");
        transactions.executeWithoutResult(tx -> {
            assertTrue(manager.deleteOne(dto));
            assertNull(manager.getById(1L));
            tx.setRollbackOnly();
        });
        assertEquals(List.of(1), ids());
        verifyNoInteractions(deletion);
        assertWarm(1L, "key:new");
        assertTrue(manager.deleteOne(dto));
        assertTrue(ids().isEmpty());
        assertEvicted(deletion, 1L, "key:new");
    }

    private String where(int index) {
        String text = sql.get(index);
        return text.substring(text.indexOf("WHERE"));
    }

    // 分页插件会缓存 COUNT 的 MappedStatement，在当前数据源记录实际预编译的语句。
    private DataSource recording(DataSource source) {
        return new DelegatingDataSource(source) {
            @Override
            public Connection getConnection() throws SQLException {
                Connection connection = super.getConnection();
                return (Connection) Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[]{Connection.class},
                    (proxy, method, args) -> {
                        try {
                            Object result = method.invoke(connection, args);
                            if ("prepareStatement".equals(method.getName())) {
                                String text = args[0].toString().replaceAll("\\s+", " ").trim();
                                sql.add(text);
                                log.info("Proxy SQL {}", text);
                            }
                            return result;
                        } catch (InvocationTargetException e) {
                            throw e.getCause();
                        }
                    });
            }
        };
    }
}
