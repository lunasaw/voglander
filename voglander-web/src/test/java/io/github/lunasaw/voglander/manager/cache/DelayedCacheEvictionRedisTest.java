package io.github.lunasaw.voglander.manager.cache;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.cache.Cache;
import org.springframework.cache.CacheManager;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ZSetOperations;
import org.springframework.data.redis.core.script.RedisScript;

import io.github.lunasaw.voglander.repository.config.RedisConfig;

/** 使用独占 Redis 测试库，执行真实的领取和确认脚本。 */
@EnabledIfSystemProperty(named = "voglander.test.mock-redis", matches = "false")
class DelayedCacheEvictionRedisTest {

    private static final String QUEUE = DelayedCacheEviction.EVICT_QUEUE_KEY;
    private final String prefix = "claim-" + UUID.randomUUID() + ":";
    private final String first = prefix + "1";
    private final String last = prefix + "2";
    private final CacheManager caches = mock(CacheManager.class);
    private final Cache cache = mock(Cache.class);
    private LettuceConnectionFactory connection;
    private StringRedisTemplate redis;
    private DelayedCacheEviction eviction;

    @BeforeEach
    void connect() {
        var config = new RedisStandaloneConfiguration("127.0.0.1", Integer.getInteger("spring.data.redis.port"));
        config.setDatabase(Integer.getInteger("spring.data.redis.database", 15));
        connection = new LettuceConnectionFactory(config);
        connection.afterPropertiesSet();
        redis = new StringRedisTemplate(connection);
        when(caches.getCache("device")).thenReturn(cache);
        eviction = new DelayedCacheEviction(redis, caches);
    }

    @AfterEach
    void close() {
        if (connection != null) {
            try {
                if (redis != null) {
                    redis.opsForZSet().remove(QUEUE, member(first), member(last));
                    redis.delete(List.of(member(first), member(last)));
                }
            } finally {
                connection.destroy();
            }
        }
    }

    private String member(String key) {
        return "device::" + key;
    }

    private Double score(String key) {
        return redis.opsForZSet().score(QUEUE, member(key));
    }

    private void seed(String key) {
        redis.opsForZSet().add(QUEUE, member(key), 1);
    }

    @Test
    void interruptedBatchIsReclaimedIncludingTheUnvisitedTail() {
        var manager = new RedisConfig().redisCacheManager(connection);
        manager.afterPropertiesSet();
        var real = manager.getCache("device");
        for (String key : List.of(first, last)) {
            real.put(key, "stale");
            seed(key);
        }
        doThrow(new AssertionError("interrupted")).when(cache).evict(first);
        assertThrows(AssertionError.class, () -> eviction.drainDue(System.currentTimeMillis()));
        verify(cache, never()).evict(last);
        assertNotNull(score(first));
        assertEquals(score(first), score(last));
        assertEquals(3L, redis.opsForZSet().zCard(QUEUE));
        assertEquals(score(first), redis.opsForZSet().score(QUEUE, onlyMarker()));
        assertNotNull(real.get(first));
        assertNotNull(real.get(last));
        var successor = new DelayedCacheEviction(redis, manager);
        await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> {
            successor.drainDue(System.currentTimeMillis());
            assertNull(score(first));
            assertNull(score(last));
            assertNull(real.get(first));
            assertNull(real.get(last));
            assertFalse(redis.hasKey(QUEUE));
        });
    }

    @Test
    void claimRemainsVisibleUntilTheWholeBatchIsComplete() {
        seed(first);
        seed(last);
        doAnswer(call -> {
            assertNotNull(score(first));
            assertNotNull(score(last));
            assertTrue(score(first) > System.currentTimeMillis());
            assertNotEquals(Math.floor(score(first)), score(first));
            return null;
        }).when(cache).evict(last);
        eviction.drainDue(System.currentTimeMillis());
        verify(cache).evict(first);
        verify(cache).evict(last);
        assertNull(score(first));
        assertNull(score(last));
    }

    @Test
    void ordinaryFailureRetriesOnlyFailedMember() {
        seed(first);
        seed(last);
        doThrow(new IllegalStateException("fail once")).doNothing().when(cache).evict(first);
        long start = System.currentTimeMillis();
        eviction.drainDue(start);
        long retry = score(first).longValue();
        assertTrue(retry >= start + 500 && retry <= System.currentTimeMillis() + 500);
        assertNull(score(last));
        eviction.drainDue(retry - 1);
        verify(cache).evict(first);
        eviction.drainDue(retry);
        verify(cache, times(2)).evict(first);
        verify(cache).evict(last);
        assertNull(score(first));
    }

    @Test
    void equalMillisecondRedeliverySurvivesBothLateSuccessAndFailure() {
        seed(first);
        seed(last);
        var replacement = new AtomicReference<Double>();
        doAnswer(call -> {
            double at = Math.floor(score(first));
            replacement.set(at);
            redis.opsForZSet().add(QUEUE, member(first), at);
            redis.opsForZSet().add(QUEUE, member(last), at);
            return null;
        }).doNothing().when(cache).evict(first);
        doThrow(new IllegalStateException("old attempt")).doNothing().when(cache).evict(last);

        eviction.drainDue(System.currentTimeMillis());
        assertNotNull(replacement.get());
        assertEquals(replacement.get(), score(first));
        assertEquals(replacement.get(), score(last));
        eviction.drainDue(replacement.get().longValue() - 1);
        verify(cache).evict(first);
        verify(cache).evict(last);
        eviction.drainDue(replacement.get().longValue());
        assertNull(score(first));
        assertNull(score(last));
    }

    @Test
    void slowerWorkerCannotFinishTheNextLease() throws Exception {
        seed(first);
        seed(last);
        var claimed = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        doAnswer(call -> {
            claimed.countDown();
            assertTrue(release.await(10, TimeUnit.SECONDS));
            return null;
        }).when(cache).evict(first);
        doThrow(new IllegalStateException("old failure")).when(cache).evict(last);
        var nextCache = mock(Cache.class);
        var nextCaches = mock(CacheManager.class);
        when(nextCaches.getCache("device")).thenReturn(nextCache);
        var next = new DelayedCacheEviction(redis, nextCaches);
        var worker = Executors.newSingleThreadExecutor();
        try {
            var old = worker.submit(() -> eviction.drainDue(System.currentTimeMillis()));
            assertTrue(claimed.await(5, TimeUnit.SECONDS));
            var original = score(first);
            // 本机时间快一分钟也不能夺走仍有效的租期。
            next.drainDue(System.currentTimeMillis() + 60_000);
            verifyNoInteractions(nextCache);
            doAnswer(call -> {
                Double current = score(first);
                assertNotNull(current);
                assertTrue(current > original);
                release.countDown();
                old.get(5, TimeUnit.SECONDS);
                assertEquals(current, score(first));
                assertEquals(current, score(last));
                return null;
            }).when(nextCache).evict(first);
            await().atMost(Duration.ofSeconds(6)).until(() -> {
                next.drainDue(System.currentTimeMillis());
                return score(first) == null;
            });
            verify(nextCache).evict(first);
            verify(nextCache).evict(last);
            assertNull(score(last));
        } finally {
            release.countDown();
            worker.shutdownNow();
            assertTrue(worker.awaitTermination(5, TimeUnit.SECONDS));
        }
    }

    @Test
    void lostClaimReplyLeavesBothMembersRecoverable() {
        seed(first);
        seed(last);
        var failed = new DelayedCacheEviction(faultyTemplate(1, true), caches);
        failed.drainDue(System.currentTimeMillis());
        verifyNoInteractions(cache);
        assertNotNull(score(first));
        assertNotNull(score(last));
        awaitRecovery();
        verify(cache).evict(first);
        verify(cache).evict(last);
    }

    @Test
    void unconfirmedEvictionsAreRepeatedButLostConfirmationReplyIsSafe() {
        seed(first);
        seed(last);
        var failed = new DelayedCacheEviction(faultyTemplate(2, false), caches);
        failed.drainDue(System.currentTimeMillis());
        verify(cache).evict(first);
        verify(cache).evict(last);
        assertNotNull(score(first));
        assertNotNull(score(last));
        awaitRecovery();
        verify(cache, times(2)).evict(first);
        verify(cache, times(2)).evict(last);

        seed(first);
        new DelayedCacheEviction(faultyTemplate(2, true), caches).drainDue(System.currentTimeMillis());
        assertNull(score(first));
        verify(cache, times(3)).evict(first);
    }

    private void awaitRecovery() {
        await().atMost(Duration.ofSeconds(5)).until(() -> {
            eviction.drainDue(System.currentTimeMillis());
            return score(first) == null && score(last) == null;
        });
    }

    private StringRedisTemplate faultyTemplate(int failOn, boolean executed) {
        return new StringRedisTemplate(connection) {
            private int calls;

            @Override
            public <T> T execute(RedisScript<T> script, List<String> keys, Object... args) {
                if (++calls != failOn) return super.execute(script, keys, args);
                if (executed) super.execute(script, keys, args);
                throw new IllegalStateException("Redis call interrupted");
            }
        };
    }

    @Test
    void delayedEvictionUsesRealDeviceTtlAndNeverRunsBeforeDue() {
        var manager = new RedisConfig().redisCacheManager(connection);
        manager.afterPropertiesSet();
        var real = manager.getCache("device");
        var delayed = new DelayedCacheEviction(redis, manager);
        real.put(first, "stale");
        long ttl = redis.getExpire(member(first), TimeUnit.MILLISECONDS);
        assertTrue(ttl > 170_000 && ttl <= 180_000);
        System.out.println("device TTL before delayed eviction (ms) = " + ttl);
        long start = System.currentTimeMillis();
        delayed.scheduleEvict("device", first);
        long due = score(first).longValue();
        assertTrue(due >= start + 500 && due <= System.currentTimeMillis() + 500);
        delayed.drainDue(due - 1);
        assertEquals("stale", real.get(first, String.class));
        delayed.drainDue(due);
        assertNull(real.get(first));
        assertNull(score(first));
    }

    @Test
    void oneTickClaimsAtMostEightBatchesOf128() {
        var members = IntStream.range(0, 1025).mapToObj(i -> member(prefix + i))
            .map(key -> ZSetOperations.TypedTuple.of(key, 1.0)).collect(Collectors.toSet());
        // 大量中断残留的过期标记排在业务成员之前，不得占用本轮的 1024 个名额。
        var expired = IntStream.range(0, 1024).mapToObj(i -> "~claim-" + UUID.randomUUID())
            .map(marker -> ZSetOperations.TypedTuple.of(marker, 0.5)).collect(Collectors.toSet());
        var calls = new AtomicInteger();
        var counted = new StringRedisTemplate(connection) {
            @Override
            public <T> T execute(RedisScript<T> script, List<String> keys, Object... args) {
                calls.incrementAndGet();
                return super.execute(script, keys, args);
            }
        };
        var consumer = new DelayedCacheEviction(counted, caches);
        try {
            assertEquals(1024L, redis.opsForZSet().add(QUEUE, expired));
            assertEquals(1025L, redis.opsForZSet().add(QUEUE, members));
            consumer.drainDue(System.currentTimeMillis());
            verify(cache, times(1024)).evict(any());
            assertEquals(16, calls.get());
            assertEquals(1L, redis.opsForZSet().zCard(QUEUE));
            consumer.drainDue(System.currentTimeMillis());
            verify(cache, times(1025)).evict(any());
            assertEquals(18, calls.get());
            assertFalse(redis.hasKey(QUEUE));
        } finally {
            redis.opsForZSet().remove(QUEUE, expired.stream().map(ZSetOperations.TypedTuple::getValue).toArray());
            redis.opsForZSet().remove(QUEUE, members.stream().map(ZSetOperations.TypedTuple::getValue).toArray());
        }
    }

    private String onlyMarker() {
        var markers = redis.opsForZSet().range(QUEUE, 0, -1).stream()
            .filter(item -> !item.contains("::")).toList();
        assertEquals(1, markers.size());
        String marker = markers.get(0);
        assertTrue(marker.startsWith("~claim-"));
        UUID.fromString(marker.substring("~claim-".length()));
        return marker;
    }

    @Test
    void repeatedConfirmationCannotRemoveNewOwnerOfReleasedScore() {
        var replay = new AtomicReference<Runnable>();
        var recording = new StringRedisTemplate(connection) {
            @Override
            public <T> T execute(RedisScript<T> script, List<String> keys, Object... args) {
                if (script.getResultType() == Long.class) {
                    replay.set(() -> assertEquals(0L, super.execute(script, keys, args)));
                }
                return super.execute(script, keys, args);
            }
        };
        var instant = Instant.now();
        var afterLease = instant.plusSeconds(2);
        var oldScore = new AtomicReference<Double>();
        var oldMarker = new AtomicReference<String>();
        doAnswer(call -> {
            oldScore.set(score(first));
            oldMarker.set(onlyMarker());
            return null;
        }).doThrow(new AssertionError("new owner interrupted")).doNothing().when(cache).evict(first);
        try (var clock = mockStatic(Instant.class, CALLS_REAL_METHODS)) {
            clock.when(Instant::now).thenReturn(instant);
            seed(first);
            new DelayedCacheEviction(recording, caches).drainDue(instant.toEpochMilli());
            assertFalse(redis.hasKey(QUEUE));
            seed(first);
            assertThrows(AssertionError.class, () -> eviction.drainDue(instant.toEpochMilli()));
            assertEquals(oldScore.get(), score(first));
            String marker = onlyMarker();
            assertNotEquals(oldMarker.get(), marker);
            replay.get().run();
            assertEquals(oldScore.get(), score(first));
            assertEquals(marker, onlyMarker());
            clock.when(Instant::now).thenReturn(afterLease);
            eviction.drainDue(afterLease.toEpochMilli());
            assertFalse(redis.hasKey(QUEUE));
        }
    }

    @Test
    void sameMicrosecondRedeliveryRejectsLateSuccess() {
        lateResultAfterRedelivery(false);
    }

    @Test
    void sameMicrosecondRedeliveryRejectsLateFailure() {
        lateResultAfterRedelivery(true);
    }

    private void lateResultAfterRedelivery(boolean fail) {
        var instant = Instant.ofEpochMilli(System.currentTimeMillis() + 60_000).plusNanos(115_000);
        var afterLease = instant.plusSeconds(2);
        var nextCache = mock(Cache.class);
        var nextCaches = mock(CacheManager.class);
        when(nextCaches.getCache("device")).thenReturn(nextCache);
        var successor = new DelayedCacheEviction(redis, nextCaches);
        var nextLease = new AtomicReference<Double>();
        doThrow(new AssertionError("second worker interrupted")).doNothing().when(nextCache).evict(first);
        seed(first);
        redis.opsForValue().set(member(first), "before");
        doAnswer(inv -> {
            Double before = score(first);
            assertTrue(redis.delete(member(first)));
            successor.scheduleEvict("device", first);
            redis.opsForValue().set(member(first), "refilled");
            assertThrows(AssertionError.class, () -> successor.drainDue(instant.toEpochMilli()));
            nextLease.set(score(first));
            assertNotNull(nextLease.get());
            assertNotEquals(before, nextLease.get());
            if (fail) throw new IllegalStateException("late failure");
            return null;
        }).when(cache).evict(first);

        // 同一成员被重新投递、重新领取，两代使用完全相同的微秒时间。
        try (var clock = mockStatic(Instant.class, CALLS_REAL_METHODS)) {
            clock.when(Instant::now).thenReturn(instant);
            eviction.drainDue(instant.toEpochMilli());
            assertNotNull(nextLease.get());
            assertEquals(nextLease.get(), score(first));
            assertEquals("refilled", redis.opsForValue().get(member(first)));
            clock.when(Instant::now).thenReturn(afterLease);
            doAnswer(call -> redis.delete(member(first))).when(nextCache).evict(first);
            successor.drainDue(instant.toEpochMilli() + 2000);
            assertNull(score(first));
            assertFalse(redis.hasKey(member(first)));
            assertFalse(redis.hasKey(QUEUE));
        }
    }
}
