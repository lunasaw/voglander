package io.github.lunasaw.voglander.manager.manager;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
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
import io.github.lunasaw.voglander.common.exception.ServiceException;
import io.github.lunasaw.voglander.common.exception.ServiceExceptionEnum;
import io.github.lunasaw.voglander.intergration.wrapper.zlm.service.StreamProxyZlmWrapperService;
import io.github.lunasaw.voglander.intergration.wrapper.zlm.service.dto.MediaOnlineRequest;
import io.github.lunasaw.voglander.manager.assembler.StreamProxyAssembler;
import io.github.lunasaw.voglander.manager.cache.DelayedCacheEviction;
import io.github.lunasaw.voglander.manager.domaon.dto.MediaNodeDTO;
import io.github.lunasaw.voglander.manager.domaon.dto.StreamProxyDTO;
import io.github.lunasaw.voglander.manager.service.impl.StreamProxyServiceImpl;
import io.github.lunasaw.voglander.repository.config.MybatisPlusConfig;
import io.github.lunasaw.voglander.repository.mapper.StreamProxyMapper;
import io.github.lunasaw.voglander.service.stream.impl.StreamProxyBizServiceImpl;
import io.github.lunasaw.voglander.web.api.zlm.StreamProxyController;
import io.github.lunasaw.voglander.web.api.zlm.assembler.StreamProxyWebAssembler;
import io.github.lunasaw.voglander.web.api.zlm.req.StreamProxyUpdateReq;
import io.github.lunasaw.voglander.web.exception.GlobalExceptionHandler;
import io.github.lunasaw.zlm.entity.MediaOnlineStatus;
import lombok.extern.slf4j.Slf4j;
import org.apache.ibatis.mapping.Environment;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;
import org.mybatis.spring.SqlSessionTemplate;
import org.mybatis.spring.transaction.SpringManagedTransactionFactory;
import org.springframework.cache.Cache;
import org.springframework.cache.CacheManager;
import org.springframework.cache.concurrent.ConcurrentMapCacheManager;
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
        cfg.addMapper(StreamProxyMapper.class);
        var session = new SqlSessionTemplate(new MybatisSqlSessionFactoryBuilder().build(cfg));
        var service = new StreamProxyServiceImpl();
        setField(service, "baseMapper", session.getMapper(StreamProxyMapper.class));
        setField(manager, "streamProxyService", service);
        setField(manager, "streamProxyAssembler", assembler);
        setField(manager, "cacheManager", caches);
        setField(controller, "streamProxyManager", manager);
        setField(controller, "streamProxyWebAssembler", new StreamProxyWebAssembler());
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
        controller.deleteBatch(Map.of("app", "live", "extend", RAW, "status", 0));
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
        assertTrue(controller.deleteBatch(Map.of("app", "live", "description", "edited")).isSuccess());
        assertEquals("代理不存在", controller.getById(2L).getMsg());
        assertEquals(List.of(1), ids());
    }

    @Test
    void syncTraversesPagesInOrder() {
        for (int id = 102; id > 0; id--) {
            seed(id, 1, "node" + id, null);
        }
        var nodes = mock(MediaNodeManager.class);
        var sync = new StreamProxyBizServiceImpl();
        setField(sync, "streamProxyManager", manager);
        setField(sync, "mediaNodeManager", nodes);
        assertEquals(102, sync.syncAllEnabledStreamProxyStatus());
        var keys = ArgumentCaptor.forClass(String.class);
        verify(nodes, times(102)).getDTOByServerId(keys.capture());
        assertEquals(java.util.stream.IntStream.rangeClosed(1, 102).mapToObj(i -> "node" + i).toList(), keys.getAllValues());
        assertEquals(106, sql.size());
        assertTrue(sql.get(0).contains("COUNT("));
        assertTrue(sql.get(102).contains("COUNT("));
        assertTrue(sql.get(1).contains("ORDER BY id ASC"));
        assertTrue(sql.get(103).contains("ORDER BY id ASC"));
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
        setField(sync, "streamProxyManager", manager);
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
        assertEquals(12, sql.size());
        assertEquals(3, sql.stream().filter(s -> s.startsWith("UPDATE")).count());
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
