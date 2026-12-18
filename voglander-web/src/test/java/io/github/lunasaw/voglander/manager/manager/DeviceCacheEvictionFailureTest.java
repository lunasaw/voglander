package io.github.lunasaw.voglander.manager.manager;

import java.util.List;

import org.junit.jupiter.api.Test;
import org.springframework.cache.CacheManager;
import org.springframework.cache.concurrent.ConcurrentMapCache;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.support.TransactionTemplate;

import io.github.lunasaw.voglander.manager.cache.DelayedCacheEviction;
import io.github.lunasaw.voglander.manager.cache.DeviceCacheKey;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class DeviceCacheEvictionFailureTest {
    private static final String CACHE = DeviceCacheKey.CACHE_NAME;
    private static final String PRIMARY = DeviceCacheKey.byId(7L);
    private static final String OLD = DeviceCacheKey.byDeviceId("old");
    private static final String NEW = DeviceCacheKey.byDeviceId("new");
    private static final String OTHER = DeviceCacheKey.byDeviceId("other");
    private final TransactionTemplate transactions = new TransactionTemplate(
        new DataSourceTransactionManager(new DriverManagerDataSource("jdbc:sqlite::memory:")));

    @Test
    void eachFailedKeyStillGetsDelayedEvictionAndDoesNotBlockTheRest() {
        for (String failed : List.of(PRIMARY, OLD, NEW)) {
            var cache = new ConcurrentMapCache(CACHE) {
                @Override
                public void evict(Object key) {
                    if (failed.equals(key)) throw new IllegalStateException("single key unavailable");
                    super.evict(key);
                }
            };
            var queue = mock(DelayedCacheEviction.class);
            var manager = manager(cache, queue);
            transactions.executeWithoutResult(status -> {
                manager.invalidateAfterCommit(7L, "old", "new");
                assertEquals(4, cache.getNativeCache().size());
                verifyNoInteractions(queue);
            });
            for (String key : List.of(PRIMARY, OLD, NEW)) {
                assertEquals(failed.equals(key), cache.get(key) != null, key);
                verify(queue).scheduleEvict(CACHE, key);
            }
            verifyNoMoreInteractions(queue);
            assertNotNull(cache.get(OTHER));
        }
    }

    @Test
    void rollbackRetainsAllKeysAndCommitSchedulesUnchangedBusinessKeyOnce() {
        var cache = new ConcurrentMapCache(CACHE);
        var queue = mock(DelayedCacheEviction.class);
        var manager = manager(cache, queue);
        transactions.executeWithoutResult(status -> {
            manager.invalidateAfterCommit(7L, "old", "new");
            status.setRollbackOnly();
        });
        assertEquals(4, cache.getNativeCache().size());
        verifyNoInteractions(queue);

        manager.invalidateAfterCommit(7L, "old", "old");
        assertNull(cache.get(PRIMARY));
        assertNull(cache.get(OLD));
        assertNotNull(cache.get(NEW));
        assertNotNull(cache.get(OTHER));
        verify(queue).scheduleEvict(CACHE, PRIMARY);
        verify(queue).scheduleEvict(CACHE, OLD);
        verifyNoMoreInteractions(queue);
    }

    private DeviceManager manager(ConcurrentMapCache cache, DelayedCacheEviction queue) {
        for (String key : List.of(PRIMARY, OLD, NEW, OTHER)) cache.put(key, key);
        var caches = mock(CacheManager.class);
        when(caches.getCache(CACHE)).thenReturn(cache);
        var manager = new DeviceManager();
        ReflectionTestUtils.setField(manager, "cacheManager", caches);
        ReflectionTestUtils.setField(manager, "delayedEviction", queue);
        return manager;
    }
}
