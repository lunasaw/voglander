package io.github.lunasaw.voglander.service.stream;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.springframework.test.util.ReflectionTestUtils.setField;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;

import javax.sql.DataSource;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.extension.spring.MybatisSqlSessionFactoryBean;
import io.github.lunasaw.voglander.common.exception.ServiceException;
import io.github.lunasaw.voglander.common.exception.ServiceExceptionEnum;
import io.github.lunasaw.voglander.intergration.wrapper.zlm.service.PushProxyZlmWrapperService;
import io.github.lunasaw.voglander.manager.assembler.PushProxyAssembler;
import io.github.lunasaw.voglander.manager.domaon.dto.PushProxyDTO;
import io.github.lunasaw.voglander.manager.manager.MediaNodeManager;
import io.github.lunasaw.voglander.manager.manager.PushProxyManager;
import io.github.lunasaw.voglander.manager.service.impl.PushProxyServiceImpl;
import io.github.lunasaw.voglander.repository.mapper.PushProxyMapper;
import io.github.lunasaw.voglander.service.stream.impl.PushProxyBizServiceImpl;
import lombok.extern.slf4j.Slf4j;
import org.apache.ibatis.executor.statement.StatementHandler;
import org.apache.ibatis.plugin.Interceptor;
import org.apache.ibatis.plugin.Intercepts;
import org.apache.ibatis.plugin.Invocation;
import org.apache.ibatis.plugin.Signature;
import org.apache.ibatis.reflection.SystemMetaObject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.beans.BeanUtils;
import org.springframework.cache.Cache;
import org.springframework.cache.CacheManager;
import org.springframework.cache.concurrent.ConcurrentMapCacheManager;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.transaction.support.TransactionTemplate;

@Slf4j
class PushProxyUpdateTargetTest {
    @TempDir
    Path directory;

    private final PushProxyBizServiceImpl service = new PushProxyBizServiceImpl();
    private final MediaNodeManager nodes = mock(MediaNodeManager.class);
    private final PushProxyZlmWrapperService remote = mock(PushProxyZlmWrapperService.class);
    private final SqlTrace trace = new SqlTrace();
    private JdbcTemplate jdbc;
    private TransactionTemplate transactions;
    private Cache cache;

    @BeforeEach
    void setup() throws Exception {
        var source = new DriverManagerDataSource("jdbc:sqlite:" + directory.resolve("push.db"));
        new ResourceDatabasePopulator(new ClassPathResource("db/voglander-sqlite.sql")).execute(source);
        initialize(source, new ConcurrentMapCacheManager("pushProxy"));
    }

    void initialize(DataSource source, CacheManager caches) throws Exception {
        jdbc = new JdbcTemplate(source);
        transactions = new TransactionTemplate(new DataSourceTransactionManager(source));
        var config = new MybatisConfiguration();
        config.addInterceptor(trace);
        config.addMapper(PushProxyMapper.class);
        var factory = new MybatisSqlSessionFactoryBean();
        factory.setDataSource(source);
        factory.setConfiguration(config);
        var persistence = new PushProxyServiceImpl();
        var session = new SqlSessionTemplate(factory.getObject());
        setField(persistence, "baseMapper", session.getMapper(PushProxyMapper.class));
        var manager = new PushProxyManager();
        setField(manager, "pushProxyService", persistence);
        setField(manager, "pushProxyAssembler", new PushProxyAssembler());
        setField(manager, "cacheManager", caches);
        setField(service, "pushProxyManager", manager);
        setField(service, "mediaNodeManager", nodes);
        setField(service, "zlmWrapperService", remote);
        cache = caches.getCache("pushProxy");
        for (long id : List.of(1L, 2L)) {
            jdbc.update("""
                INSERT INTO tb_push_proxy(id,app,stream,dst_url,status,online_status,proxy_key,server_id,description)
                VALUES(?, 'live', ?, 'rtmp://host.invalid/live', 0, 0, ?, 'node', ?)
                """, id, "stream-" + id, "proxy-" + id, "original-" + id);
            cache.put(id, "warm");
            cache.put("key:proxy-" + id, "warm");
        }
        cache.put("key:changed", "warm");
    }

    @AfterEach
    void noExternalActions() {
        verifyNoInteractions(nodes, remote);
    }

    private PushProxyDTO change() {
        var dto = new PushProxyDTO();
        dto.setDescription("changed");
        return dto;
    }

    private boolean update(Long id, PushProxyDTO dto) {
        var before = new PushProxyDTO();
        BeanUtils.copyProperties(dto, before);
        try {
            return service.updatePushProxyWithRecreation(id, dto);
        } finally {
            assertEquals(before, dto);
        }
    }

    private List<String> descriptions() {
        return jdbc.queryForList("SELECT description FROM tb_push_proxy ORDER BY id", String.class);
    }

    private void assertUnchanged() {
        assertEquals(List.of("original-1", "original-2"), descriptions());
        assertTrue(trace.affected.isEmpty());
        for (Object key : List.of(1L, 2L, "key:proxy-1", "key:proxy-2", "key:changed")) {
            assertEquals("warm", cache.get(key, String.class));
        }
    }

    private void assertIdLookup() {
        assertTrue(trace.sql.get(0).endsWith("WHERE (id = ?) limit 1"), trace.sql.toString());
    }

    private void assertOneWrite(long id) {
        assertEquals(2, trace.sql.size());
        assertIdLookup();
        assertTrue(trace.sql.get(1).endsWith("WHERE id=?"), trace.sql.toString());
        assertEquals(List.of(id), trace.targets);
        assertEquals(List.of(1), trace.affected);
    }

    private void assertUpdateFailure(ServiceException error) {
        assertEquals(ServiceExceptionEnum.BUSINESS_EXCEPTION.getCode(), error.getCode());
        assertEquals(ServiceExceptionEnum.BUSINESS_EXCEPTION.getMessage(), error.getMessage());
    }

    @Test
    void parameterAloneTargetsSecondRow() {
        assertTrue(update(2L, change()));
        assertEquals(List.of("original-1", "changed"), descriptions());
        assertOneWrite(2L);
        assertNull(cache.get(2L));
        assertNull(cache.get("key:proxy-2"));
        assertNotNull(cache.get(1L));
        assertNotNull(cache.get("key:proxy-1"));
    }

    @Test
    void matchingIdsCommitOnlyTargetAndEvictKeys() {
        var dto = change();
        dto.setId(1L);
        dto.setProxyKey("changed");
        transactions.executeWithoutResult(tx -> {
            assertTrue(update(1L, dto));
            assertEquals(List.of("changed", "original-2"), descriptions());
        });
        assertOneWrite(1L);
        assertEquals(List.of("changed", "original-2"), descriptions());
        assertEquals(List.of("changed", "proxy-2"), jdbc.queryForList(
            "SELECT proxy_key FROM tb_push_proxy ORDER BY id", String.class));
        assertNull(cache.get(1L));
        assertNull(cache.get("key:proxy-1"));
        assertNull(cache.get("key:changed"));
        assertNotNull(cache.get(2L));
        assertNotNull(cache.get("key:proxy-2"));
    }

    @Test
    void rejectsDifferentIdsBeforeSql() {
        var dto = change();
        dto.setId(2L);
        assertThrows(IllegalArgumentException.class, () -> update(1L, dto));
        assertTrue(trace.sql.isEmpty());
        assertUnchanged();
    }

    @Test
    void missingTargetCannotFallBackToOtherSelectors() {
        var dto = change();
        dto.setApp("live");
        dto.setStream("stream-2");
        dto.setProxyKey("proxy-2");
        assertUpdateFailure(assertThrows(ServiceException.class, () -> update(99L, dto)));
        assertEquals(1, trace.sql.size());
        assertIdLookup();
        assertUnchanged();
    }

    @Test
    void missingMatchingIdPreservesBusinessError() {
        var dto = change();
        dto.setId(99L);
        assertUpdateFailure(assertThrows(ServiceException.class, () -> update(99L, dto)));
        assertEquals(1, trace.sql.size());
        assertIdLookup();
        assertUnchanged();
    }

    @Test
    void nullChecksStayBeforeSql() {
        assertEquals("推流代理ID不能为空", assertThrows(IllegalArgumentException.class,
            () -> service.updatePushProxyWithRecreation(null, null)).getMessage());
        assertEquals("更新信息不能为空", assertThrows(IllegalArgumentException.class,
            () -> service.updatePushProxyWithRecreation(1L, null)).getMessage());
        assertTrue(trace.sql.isEmpty());
        assertUnchanged();
    }

    @Test
    void proxyKeyIsContentNotSelector() {
        var dto = change();
        dto.setProxyKey("proxy-2");
        assertTrue(update(1L, dto));
        assertEquals(List.of("changed", "original-2"), descriptions());
        assertOneWrite(1L);
        assertEquals(List.of("proxy-2", "proxy-2"), jdbc.queryForList(
            "SELECT proxy_key FROM tb_push_proxy ORDER BY id", String.class));
        assertNull(cache.get(1L));
        assertNotNull(cache.get(2L));
    }

    @Test
    void duplicateStreamCannotRedirectWrite() {
        var dto = change();
        dto.setApp("live");
        dto.setStream("stream-2");
        assertUpdateFailure(assertThrows(ServiceException.class, () -> update(1L, dto)));
        assertIdLookup();
        assertEquals(List.of(1L), trace.targets);
        assertUnchanged();
    }

    @Test
    void outerRollbackRestoresBothRows() {
        transactions.executeWithoutResult(tx -> {
            assertTrue(update(2L, change()));
            assertEquals(List.of("original-1", "changed"), descriptions());
            tx.setRollbackOnly();
        });
        assertOneWrite(2L);
        assertEquals(List.of("original-1", "original-2"), descriptions());
        assertNotNull(cache.get(1L));
        assertNotNull(cache.get("key:proxy-1"));
    }

    @Test
    void singleArgumentOverloadStillUsesBusinessKey() {
        var dto = change();
        dto.setProxyKey("proxy-2");
        assertTrue(service.updatePushProxyWithRecreation(dto));
        assertEquals(List.of("original-1", "changed"), descriptions());
        assertEquals(List.of(2L), trace.targets);
        assertEquals(List.of(1), trace.affected);
    }

    @Intercepts({
        @Signature(type = StatementHandler.class, method = "prepare", args = {Connection.class, Integer.class}),
        @Signature(type = StatementHandler.class, method = "update", args = Statement.class)
    })
    static class SqlTrace implements Interceptor {
        final List<String> sql = new ArrayList<>();
        final List<Long> targets = new ArrayList<>();
        final List<Integer> affected = new ArrayList<>();

        @Override
        public Object intercept(Invocation invocation) throws Throwable {
            var bound = ((StatementHandler) invocation.getTarget()).getBoundSql();
            if ("prepare".equals(invocation.getMethod().getName())) {
                String text = bound.getSql().replaceAll("\\s+", " ").trim();
                sql.add(text);
                log.info("Push SQL {}", text);
                return invocation.proceed();
            }
            var params = bound.getParameterMappings();
            String property = params.get(params.size() - 1).getProperty();
            var id = (Long) SystemMetaObject.forObject(bound.getParameterObject()).getValue(property);
            targets.add(id);
            log.info("Push target {}", id);
            Object count = invocation.proceed();
            affected.add((Integer) count);
            log.info("Push affected {}", count);
            return count;
        }
    }
}
