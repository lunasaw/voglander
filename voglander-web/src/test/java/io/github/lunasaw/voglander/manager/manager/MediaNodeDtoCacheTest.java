package io.github.lunasaw.voglander.manager.manager;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.springframework.test.util.ReflectionTestUtils.setField;

import java.nio.file.Path;
import java.sql.SQLTimeoutException;
import java.sql.Statement;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

import org.apache.ibatis.executor.statement.StatementHandler;
import org.apache.ibatis.plugin.Interceptor;
import org.apache.ibatis.plugin.Intercepts;
import org.apache.ibatis.plugin.Invocation;
import org.apache.ibatis.plugin.Signature;
import org.apache.ibatis.session.ResultHandler;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.cache.CacheManager;
import org.springframework.cache.annotation.EnableCaching;
import org.springframework.cache.concurrent.ConcurrentMapCache;
import org.springframework.cache.support.NoOpCache;
import org.springframework.cache.support.SimpleCacheManager;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.core.io.ClassPathResource;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.data.redis.serializer.SerializationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.EnableTransactionManagement;
import org.springframework.transaction.support.TransactionTemplate;
import org.sqlite.SQLiteDataSource;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.extension.spring.MybatisSqlSessionFactoryBean;

import io.github.lunasaw.voglander.manager.assembler.MediaNodeAssembler;
import io.github.lunasaw.voglander.manager.cache.DelayedCacheEviction;
import io.github.lunasaw.voglander.manager.domaon.dto.MediaNodeDTO;
import io.github.lunasaw.voglander.manager.service.impl.MediaNodeServiceImpl;
import io.github.lunasaw.voglander.repository.entity.MediaNodeDO;
import io.github.lunasaw.voglander.repository.mapper.MediaNodeMapper;

class MediaNodeDtoCacheTest {
    private static final Long ID = 41L;
    private static final Long UNRELATED_ID = 42L;
    private static final Long MISSING_ID = 99L;
    private static final String OLD_SERVER = "node-original";
    private static final String NEW_SERVER = "node-renamed";
    private static final String UNRELATED_SERVER = "node-unrelated";
    private static final String ORIGINAL_NAME = "Original node";
    private static final String RENAMED_NAME = "Renamed node";

    @TempDir
    Path directory;

    private final NodeSelectCounter selects = new NodeSelectCounter();
    private AnnotationConfigApplicationContext context;
    private MediaNodeManager nodes;
    private JdbcTemplate jdbc;
    private NodeCache cache;
    private TransactionTemplate transactions;

    @BeforeEach
    void openContext() throws Exception {
        var source = new SQLiteDataSource();
        source.setUrl("jdbc:sqlite:" + directory.resolve("media-node.db"));
        new ResourceDatabasePopulator(new ClassPathResource("db/voglander-sqlite.sql")).execute(source);
        jdbc = new JdbcTemplate(source);
        jdbc.update("INSERT INTO tb_media_node (id, server_id, name, host, secret) VALUES (?, ?, ?, ?, ?)",
            ID, OLD_SERVER, ORIGINAL_NAME, "http://192.0.2.10", "test-node-secret");
        jdbc.update("INSERT INTO tb_media_node (id, server_id, name, host, secret) VALUES (?, ?, ?, ?, ?)",
            UNRELATED_ID, UNRELATED_SERVER, "Other node", "http://192.0.2.11", "other-test-node-secret");

        var mybatis = new MybatisConfiguration();
        mybatis.setMapUnderscoreToCamelCase(true);
        mybatis.addInterceptor(selects);
        mybatis.addMapper(MediaNodeMapper.class);
        var factory = new MybatisSqlSessionFactoryBean();
        factory.setDataSource(source);
        factory.setConfiguration(mybatis);
        var mapper = new SqlSessionTemplate(factory.getObject()).getMapper(MediaNodeMapper.class);

        context = new AnnotationConfigApplicationContext();
        context.registerBean(MediaNodeMapper.class, () -> mapper);
        context.registerBean(PlatformTransactionManager.class, () -> new DataSourceTransactionManager(source));
        context.register(CacheConfiguration.class, MediaNodeAssembler.class, MediaNodeServiceImpl.class, MediaNodeManager.class);
        context.refresh();

        nodes = context.getBean(MediaNodeManager.class);
        cache = assertInstanceOf(NodeCache.class, context.getBean(CacheManager.class).getCache("mediaNode"));
        transactions = new TransactionTemplate(context.getBean(PlatformTransactionManager.class));
    }

    @AfterEach
    void closeContext() {
        if (context != null) {
            context.close();
        }
    }

    @Test
    void dtoReadsByServerIdShareOneSqlAndCacheEntity() {
        assertCachedDto(() -> nodes.getDTOByServerId(OLD_SERVER), serverKey(OLD_SERVER));
    }

    @Test
    void dtoReadsByPrimaryIdShareOneSqlAndCacheEntity() {
        assertCachedDto(() -> nodes.getMediaNodeDTOById(ID), ID);
    }

    @Test
    void lateQueriesDoNotPublishEitherKeyAfterRenameAndDisable() throws Exception {
        var barrier = new ReadBarrier();
        selects.afterQuery = barrier::pause;
        renameWhileReadsPaused(barrier);

        assertEquals(0, cache.puts.get(), "迟到的查询应在写缓存前被拦截");
        assertCommittedViews();
    }

    @Test
    void lateCacheWritesAreEvictedForBothKeysAfterRenameAndDisable() throws Exception {
        var barrier = new ReadBarrier();
        cache.beforePut = barrier::pause;
        renameWhileReadsPaused(barrier);

        assertEquals(2, cache.puts.get(), "两个写入都已越过查询后的检查");
        assertCommittedViews();
    }

    @Test
    void disabledCacheDoesNotHideDatabaseChangesForEitherKey() {
        var caches = context.getBean(SimpleCacheManager.class);
        caches.setCaches(List.of(new NoOpCache("mediaNode")));
        caches.initializeCaches();

        assertEquals(ORIGINAL_NAME, nodes.getDTOByServerId(OLD_SERVER).getName());
        assertEquals(ORIGINAL_NAME, nodes.getMediaNodeDTOById(ID).getName());
        jdbc.update("UPDATE tb_media_node SET enabled = 0 WHERE id = ?", ID);
        assertEquals(false, nodes.getDTOByServerId(OLD_SERVER).getEnabled());
        assertEquals(false, nodes.getMediaNodeDTOById(ID).getEnabled());
        assertEquals(4, selects.count());
    }

    @Test
    void missingCacheRegionFallsBackToSqlForBothKeys() {
        var caches = context.getBean(SimpleCacheManager.class);
        caches.setCaches(List.of());
        caches.initializeCaches();
        assertNull(caches.getCache("mediaNode"));

        assertEquals(ORIGINAL_NAME, nodes.getDTOByServerId(OLD_SERVER).getName());
        assertEquals(ORIGINAL_NAME, nodes.getMediaNodeDTOById(ID).getName());
        assertEquals(ID, nodes.updateMediaNode(rename()));
        assertNull(nodes.getDTOByServerId(OLD_SERVER));
        assertEquals(NEW_SERVER, nodes.getMediaNodeDTOById(ID).getServerId());
        assertNull(caches.getCache("mediaNode"));
    }

    private void renameWhileReadsPaused(ReadBarrier barrier) throws Exception {
        var pool = Executors.newFixedThreadPool(2);
        try {
            var byId = pool.submit(() -> nodes.getMediaNodeDTOById(ID));
            var byServer = pool.submit(() -> nodes.getDTOByServerId(OLD_SERVER));
            assertTrue(barrier.arrived.await(5, TimeUnit.SECONDS), "两个读取均应到达屏障");
            transactions.executeWithoutResult(status -> {
                var update = rename();
                update.setEnabled(false);
                assertEquals(ID, nodes.updateMediaNode(update));
            });
            assertEquals(NEW_SERVER, storedServerId());
            assertEquals(0, jdbc.queryForObject("SELECT enabled FROM tb_media_node WHERE id = ?", Integer.class, ID));

            // 等待超过延迟双删的 500ms 窗口，模拟第二次清理也已完成。
            Thread.sleep(550);
            cache.evict(ID);
            cache.evict(serverKey(OLD_SERVER));
            barrier.resume.countDown();
            for (var read : List.of(byId, byServer)) {
                var prior = read.get(5, TimeUnit.SECONDS);
                assertEquals(OLD_SERVER, prior.getServerId());
                assertTrue(prior.getEnabled());
            }
        } finally {
            barrier.resume.countDown();
            pool.shutdownNow();
            assertTrue(pool.awaitTermination(5, TimeUnit.SECONDS));
        }
    }

    private void assertCommittedViews() {
        assertAll(
            () -> assertNull(cache.get(ID)),
            () -> assertNull(cache.get(serverKey(OLD_SERVER))),
            () -> assertNull(nodes.getDTOByServerId(OLD_SERVER)),
            () -> assertEquals(NEW_SERVER, nodes.getMediaNodeDTOById(ID).getServerId()),
            () -> assertEquals(false, nodes.getMediaNodeDTOById(ID).getEnabled()),
            () -> assertEquals(false, nodes.getDTOByServerId(NEW_SERVER).getEnabled()));
    }

    @Test
    void updateEvictsPrimaryAndBothServerKeysAndPreservesUnrelatedEntries() {
        seedCache();
        var unrelated = cache.get(UNRELATED_ID).get();

        assertEquals(ID, nodes.updateMediaNode(rename()));

        assertAll(
            () -> assertNull(cache.get(ID)),
            () -> assertNull(cache.get(serverKey(OLD_SERVER))),
            () -> assertNull(cache.get(serverKey(NEW_SERVER))),
            () -> assertSame(unrelated, cache.get(UNRELATED_ID).get()),
            () -> assertSame(unrelated, cache.get(serverKey(UNRELATED_SERVER)).get()));
        assertNull(nodes.getDTOByServerId(OLD_SERVER));
        assertEquals(RENAMED_NAME, nodes.getDTOByServerId(NEW_SERVER).getName());
        assertEquals(NEW_SERVER, nodes.getMediaNodeDTOById(ID).getServerId());
    }

    @Test
    void deleteEvictsBothKeysAndPreservesUnrelatedEntries() {
        seedCache();
        var unrelated = cache.get(UNRELATED_ID).get();

        assertTrue(nodes.deleteMediaNodeById(ID));

        assertAll(
            () -> assertNull(cache.get(ID)),
            () -> assertNull(cache.get(serverKey(OLD_SERVER))),
            () -> assertSame(unrelated, cache.get(UNRELATED_ID).get()),
            () -> assertSame(unrelated, cache.get(serverKey(UNRELATED_SERVER)).get()));
        assertNull(nodes.getDTOByServerId(OLD_SERVER));
        assertNull(nodes.getMediaNodeDTOById(ID));
        assertEquals(UNRELATED_SERVER, nodes.getMediaNodeDTOById(UNRELATED_ID).getServerId());
    }

    @Test
    void primaryEvictionTimeoutStillSchedulesEveryKeyOnlyOnCommit() {
        seedCache();
        var scheduled = failPrimaryEviction();
        transactions.executeWithoutResult(status -> {
            assertEquals(ID, nodes.updateMediaNode(rename()));
            verifyNoInteractions(scheduled);
            status.setRollbackOnly();
        });
        verifyNoInteractions(scheduled);
        assertEquals(OLD_SERVER, storedServerId());
        assertNotNull(cache.get(ID));
        assertNotNull(cache.get(serverKey(OLD_SERVER)));
        assertNotNull(cache.get(serverKey(NEW_SERVER)));

        transactions.executeWithoutResult(status -> {
            assertEquals(ID, nodes.updateMediaNode(rename()));
            verifyNoInteractions(scheduled);
        });
        assertOtherKeysEvictedAndAllScheduled(scheduled);
    }

    @Test
    void outsideTransactionEvictsOtherKeysThenRethrowsOriginalTimeout() {
        seedCache();
        var scheduled = failPrimaryEviction();
        assertSame(cache.evictionTimeout, assertThrows(QueryTimeoutException.class, () -> nodes.updateMediaNode(rename())));
        assertOtherKeysEvictedAndAllScheduled(scheduled);
    }

    private DelayedCacheEviction failPrimaryEviction() {
        cache.evictionTimeout = new QueryTimeoutException("Redis DEL timeout");
        var scheduled = mock(DelayedCacheEviction.class);
        setField(nodes, "delayedEviction", scheduled);
        return scheduled;
    }

    private void assertOtherKeysEvictedAndAllScheduled(DelayedCacheEviction scheduled) {
        assertAll(
            () -> assertEquals(NEW_SERVER, storedServerId()),
            () -> assertNotNull(cache.get(ID)),
            () -> assertNull(cache.get(serverKey(OLD_SERVER))),
            () -> assertNull(cache.get(serverKey(NEW_SERVER))),
            () -> assertNotNull(cache.get(UNRELATED_ID)),
            () -> assertNull(nodes.getDTOByServerId(OLD_SERVER)),
            () -> verify(scheduled).scheduleEvict("mediaNode", ID.toString()),
            () -> verify(scheduled).scheduleEvict("mediaNode", serverKey(OLD_SERVER)),
            () -> verify(scheduled).scheduleEvict("mediaNode", serverKey(NEW_SERVER)));
        verifyNoMoreInteractions(scheduled);
    }

    @Test
    void updatePreservesCacheUntilOuterCommit() {
        seedCache();
        var original = cache.get(ID).get();
        var newKey = cache.get(serverKey(NEW_SERVER)).get();

        transactions.executeWithoutResult(status -> {
            assertEquals(ID, nodes.updateMediaNode(rename()));
            assertEquals(NEW_SERVER, storedServerId());
            assertAll(
                () -> assertSame(original, cache.get(ID, MediaNodeDO.class)),
                () -> assertSame(original, cache.get(serverKey(OLD_SERVER), MediaNodeDO.class)),
                () -> assertSame(newKey, cache.get(serverKey(NEW_SERVER), MediaNodeDO.class)));
        });

        assertAll(
            () -> assertNull(cache.get(ID)),
            () -> assertNull(cache.get(serverKey(OLD_SERVER))),
            () -> assertNull(cache.get(serverKey(NEW_SERVER))));
        assertEquals(NEW_SERVER, storedServerId());
        assertEquals(RENAMED_NAME, nodes.getMediaNodeDTOById(ID).getName());
    }

    @Test
    void updatePreservesCacheAndDatabaseRowOnOuterRollback() {
        seedCache();
        var original = cache.get(ID).get();
        var newKey = cache.get(serverKey(NEW_SERVER)).get();

        transactions.executeWithoutResult(status -> {
            assertEquals(ID, nodes.updateMediaNode(rename()));
            assertEquals(NEW_SERVER, storedServerId());
            status.setRollbackOnly();
        });

        assertAll(
            () -> assertSame(original, cache.get(ID, MediaNodeDO.class)),
            () -> assertSame(original, cache.get(serverKey(OLD_SERVER), MediaNodeDO.class)),
            () -> assertSame(newKey, cache.get(serverKey(NEW_SERVER), MediaNodeDO.class)),
            () -> assertEquals(OLD_SERVER, storedServerId()));
        assertEquals(ORIGINAL_NAME, nodes.getDTOByServerId(OLD_SERVER).getName());
    }

    @Test
    void missingReadsAreNotCachedByEitherKey() {
        assertNull(nodes.getDTOByServerId("node-missing"));
        assertNull(nodes.getDTOByServerId("node-missing"));
        assertNull(nodes.getMediaNodeDTOById(MISSING_ID));
        assertNull(nodes.getMediaNodeDTOById(MISSING_ID));

        assertAll(
            () -> assertEquals(4, selects.count()),
            () -> assertNull(cache.get(serverKey("node-missing"))),
            () -> assertNull(cache.get(MISSING_ID)));
    }

    @Test
    void transactionReadsWithColdCacheDoNotPublishUncommittedValues() {
        transactions.executeWithoutResult(status -> {
            jdbc.update("UPDATE tb_media_node SET name = ? WHERE id = ?", RENAMED_NAME, ID);
            assertEquals(RENAMED_NAME, nodes.getDTOByServerId(OLD_SERVER).getName());
            assertEquals(RENAMED_NAME, nodes.getMediaNodeDTOById(ID).getName());
            assertAll(
                () -> assertNull(cache.get(serverKey(OLD_SERVER))),
                () -> assertNull(cache.get(ID)));
            status.setRollbackOnly();
        });

        assertEquals(ORIGINAL_NAME, nodes.getDTOByServerId(OLD_SERVER).getName());
        assertEquals(ORIGINAL_NAME, nodes.getMediaNodeDTOById(ID).getName());
    }

    @Test
    void activeTransactionUsesItsOwnViewEvenWhenTheCacheIsWarm() {
        seedCache();
        transactions.executeWithoutResult(status -> {
            jdbc.update("UPDATE tb_media_node SET name = ? WHERE id = ?", RENAMED_NAME, ID);
            assertEquals(RENAMED_NAME, nodes.getDTOByServerId(OLD_SERVER).getName());
            assertEquals(RENAMED_NAME, nodes.getMediaNodeDTOById(ID).getName());
            status.setRollbackOnly();
        });
        assertEquals(ORIGINAL_NAME, nodes.getDTOByServerId(OLD_SERVER).getName());
        assertEquals(ORIGINAL_NAME, nodes.getMediaNodeDTOById(ID).getName());
    }

    @Test
    void redisFailureDoesNotBlockTheOriginalDatabaseLookup() {
        CacheManager failing = mock(CacheManager.class);
        org.mockito.Mockito.when(failing.getCache("mediaNode"))
            .thenThrow(new org.springframework.data.redis.RedisConnectionFailureException("unavailable"));
        setField(nodes, "cacheManager", failing);

        assertEquals(ORIGINAL_NAME, nodes.getDTOByServerId(OLD_SERVER).getName());
        assertEquals(ORIGINAL_NAME, nodes.getMediaNodeDTOById(ID).getName());
        assertEquals(2, selects.count());
        assertNull(cache.get(ID));
        assertNull(cache.get(serverKey(OLD_SERVER)));
    }

    @Test
    void redisReadTimeoutFallsBackToOneQueryPerKey() {
        cache.beforeGet = () -> { throw new QueryTimeoutException("Redis GET timeout"); };
        assertOriginalRowsReadOnce(0);
    }

    @Test
    void redisWriteTimeoutReturnsAlreadySelectedRows() {
        cache.beforePut = () -> { throw new QueryTimeoutException("Redis SET timeout"); };
        assertOriginalRowsReadOnce(2);
    }

    @Test
    void serializationFailureDoesNotRepeatTheQuery() {
        cache.beforePut = () -> { throw new SerializationException("write failed"); };
        assertOriginalRowsReadOnce(2);
    }

    @Test
    void databaseTimeoutPropagatesWithoutRetryForEitherKey() {
        selects.timeout = true;
        assertAll(
            () -> assertThrows(QueryTimeoutException.class, () -> nodes.getDTOByServerId(OLD_SERVER)),
            () -> assertThrows(QueryTimeoutException.class, () -> nodes.getMediaNodeDTOById(ID)),
            () -> assertEquals(2, selects.count()),
            () -> assertEquals(0, cache.puts.get()));
    }

    private void assertOriginalRowsReadOnce(int expectedPutAttempts) {
        assertAll(
            () -> assertEquals(ORIGINAL_NAME, nodes.getDTOByServerId(OLD_SERVER).getName()),
            () -> assertEquals(ORIGINAL_NAME, nodes.getMediaNodeDTOById(ID).getName()),
            () -> assertEquals(2, selects.count()),
            () -> assertEquals(2, cache.lookups.get()),
            () -> assertEquals(expectedPutAttempts, cache.puts.get()),
            () -> assertTrue(cache.getNativeCache().isEmpty()));
    }

    private void assertCachedDto(Supplier<MediaNodeDTO> read, Object key) {
        var first = read.get();
        assertNotNull(first);
        assertEquals(ORIGINAL_NAME, first.getName());
        first.setName("local DTO mutation");

        var second = read.get();
        assertNotNull(second);
        assertAll(
            () -> assertEquals(1, selects.count(), "第二次读取应命中代理缓存"),
            () -> assertNotSame(first, second),
            () -> assertEquals(ORIGINAL_NAME, second.getName()),
            () -> {
                var entry = cache.get(key);
                assertNotNull(entry, "应沿用已有缓存键");
                var stored = assertInstanceOf(MediaNodeDO.class, entry.get());
                assertEquals(ID, stored.getId());
                assertEquals(ORIGINAL_NAME, stored.getName());
            });
    }

    private void seedCache() {
        // Seed the committed values directly to isolate mutation and transaction timing from DTO read cache hits.
        var original = MediaNodeDTO.convertDO(nodes.getMediaNodeDTOById(ID));
        var unrelated = MediaNodeDTO.convertDO(nodes.getMediaNodeDTOById(UNRELATED_ID));
        cache.put(ID, original);
        cache.put(serverKey(OLD_SERVER), original);
        cache.put(UNRELATED_ID, unrelated);
        cache.put(serverKey(UNRELATED_SERVER), unrelated);

        var staleNewKey = new MediaNodeDO();
        staleNewKey.setServerId(NEW_SERVER);
        staleNewKey.setName("old cache entry for new key");
        cache.put(serverKey(NEW_SERVER), staleNewKey);
    }

    private String storedServerId() {
        return jdbc.queryForObject("SELECT server_id FROM tb_media_node WHERE id = ?", String.class, ID);
    }

    private static MediaNodeDTO rename() {
        var dto = new MediaNodeDTO();
        dto.setId(ID);
        dto.setServerId(NEW_SERVER);
        dto.setName(RENAMED_NAME);
        return dto;
    }

    private static String serverKey(String serverId) {
        return "unique:" + serverId;
    }

    // 仅通过本测试的 context.register 加载，避免应用扫描到固定的 mediaNode 缓存列表。
    @EnableCaching(proxyTargetClass = true)
    @EnableTransactionManagement(proxyTargetClass = true)
    static class CacheConfiguration {
        @Bean
        SimpleCacheManager cacheManager() {
            var manager = new SimpleCacheManager();
            manager.setCaches(List.of(new NodeCache()));
            return manager;
        }
    }

    static final class ReadBarrier {
        final CountDownLatch arrived = new CountDownLatch(2);
        final CountDownLatch resume = new CountDownLatch(1);

        void pause() {
            if (arrived.getCount() == 0) {
                return; // 两个读取已就绪，放行写事务自己的查询。
            }
            arrived.countDown();
            try {
                assertTrue(resume.await(10, TimeUnit.SECONDS), "等待更新提交超时");
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new AssertionError(e);
            }
        }
    }

    static final class NodeCache extends ConcurrentMapCache {
        final AtomicInteger lookups = new AtomicInteger();
        final AtomicInteger puts = new AtomicInteger();
        QueryTimeoutException evictionTimeout;
        Runnable beforeGet = () -> {};
        Runnable beforePut = () -> {};

        NodeCache() {
            super("mediaNode");
        }

        @Override
        public void evict(Object key) {
            if (ID.equals(key) && evictionTimeout != null) {
                throw evictionTimeout;
            }
            super.evict(key);
        }

        @Override
        protected Object lookup(Object key) {
            lookups.incrementAndGet();
            beforeGet.run();
            return super.lookup(key);
        }

        @Override
        public void put(Object key, Object value) {
            puts.incrementAndGet();
            beforePut.run();
            super.put(key, value);
        }
    }

    @Intercepts(@Signature(type = StatementHandler.class, method = "query", args = {Statement.class, ResultHandler.class}))
    static final class NodeSelectCounter implements Interceptor {
        private final AtomicInteger reads = new AtomicInteger();
        Runnable afterQuery = () -> {};
        boolean timeout;

        @Override
        public Object intercept(Invocation invocation) throws Throwable {
            var handler = (StatementHandler) invocation.getTarget();
            String sql = handler.getBoundSql().getSql().stripLeading().toLowerCase(Locale.ROOT);
            Object result = invocation.proceed();
            if (sql.startsWith("select") && sql.contains("tb_media_node")) {
                reads.incrementAndGet();
                if (timeout) {
                    throw new SQLTimeoutException("media node SQL timeout");
                }
                afterQuery.run();
            }
            return result;
        }

        int count() {
            return reads.get();
        }
    }
}
