package io.github.lunasaw.voglander.manager.cache;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import java.util.List;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.cache.Cache;
import org.springframework.cache.CacheManager;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ZSetOperations;
import org.springframework.data.redis.core.script.RedisScript;

import lombok.extern.slf4j.Slf4j;

/**
 * Phase 1: 延迟双删单元测试
 * 验证：写操作触发立即 evict + 500ms 后二次 evict（通过 Redis ZSet）
 *
 * @author luna
 */
@Slf4j
@ExtendWith(MockitoExtension.class)
class DelayedCacheEvictionTest {

    @Mock
    private StringRedisTemplate redisTemplate;

    @Mock
    private ZSetOperations<String, String> zsetOps;

    @Mock
    private CacheManager cacheManager;

    @Mock
    private Cache cache;

    private DelayedCacheEviction eviction;

    @BeforeEach
    void setUp() {
        eviction = new DelayedCacheEviction(redisTemplate, cacheManager);
    }

    @Test
    void testScheduleEvictEnqueuesKeyToRedisZSet() {
        // 调用 scheduleEvict 后，应将 "cacheName:key" 放入 Redis ZSet
        when(redisTemplate.opsForZSet()).thenReturn(zsetOps);
        eviction.scheduleEvict("device", "deviceId:123");

        ArgumentCaptor<String> memberCaptor = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<Double> scoreCaptor = ArgumentCaptor.forClass(Double.class);
        verify(zsetOps, times(1)).add(
            eq(DelayedCacheEviction.EVICT_QUEUE_KEY),
            memberCaptor.capture(),
            scoreCaptor.capture()
        );

        String member = memberCaptor.getValue();
        double score = scoreCaptor.getValue();

        assertEquals("device::deviceId:123", member, "member 格式应为 cacheName::key");
        assertTrue(score > System.currentTimeMillis(), "score 应大于当前时间戳（延迟后的到期时间）");
        assertTrue(score <= System.currentTimeMillis() + 2000, "score 延迟不超过 2s");
        log.info("scheduleEvict 写入 ZSet: member={}, score={}", member, score);
    }

    @Test
    void schedulingFailureKeepsTheExistingFallback() {
        when(redisTemplate.opsForZSet()).thenThrow(new IllegalStateException("Redis unavailable"));
        assertDoesNotThrow(() -> eviction.scheduleEvict("device", "deviceId:123"));
        verifyNoInteractions(cacheManager);
    }

    @Test
    void testDrainDueEvictsClaimedEntries() {
        long nowMs = System.currentTimeMillis();
        var marker = ArgumentCaptor.forClass(String.class);
        when(redisTemplate.execute(any(RedisScript.class), eq(List.of(DelayedCacheEviction.EVICT_QUEUE_KEY)),
            eq(Long.toString(nowMs)), eq("128"), anyString(), marker.capture()))
            .thenReturn(List.of("1000.5", "device::deviceId:123", "device::id:456"));
        when(cacheManager.getCache("device")).thenReturn(cache);

        eviction.drainDue(nowMs);

        verify(cache).evict("deviceId:123");
        verify(cache).evict("id:456");
        verify(redisTemplate).execute(any(RedisScript.class), eq(List.of(DelayedCacheEviction.EVICT_QUEUE_KEY)),
            eq("1000.5"), eq(marker.getValue()), eq("device::deviceId:123"), eq("0"), eq("device::id:456"), eq("0"));
        verifyNoInteractions(zsetOps);
    }

    @Test
    void testDrainDueSkipsIfNothingClaimed() {
        when(redisTemplate.execute(any(RedisScript.class), anyList(), anyString(), anyString(), anyString(), startsWith("~claim-")))
            .thenReturn(List.of());
        eviction.drainDue(System.currentTimeMillis());
        verifyNoInteractions(cacheManager);
    }

    @Test
    void testDrainDueRetriesFailedEntryWithoutDroppingOthers() {
        when(redisTemplate.execute(any(RedisScript.class), anyList(), anyString(), anyString(), anyString(), startsWith("~claim-")))
            .thenReturn(List.of("1000.5", "device::bad", "device::good"));
        when(cacheManager.getCache("device")).thenReturn(cache);
        doThrow(new IllegalStateException("temporarily unavailable")).when(cache).evict("bad");

        long start = System.currentTimeMillis();
        eviction.drainDue(start);

        var retry = ArgumentCaptor.forClass(String.class);
        verify(redisTemplate).execute(any(RedisScript.class), eq(List.of(DelayedCacheEviction.EVICT_QUEUE_KEY)),
            eq("1000.5"), startsWith("~claim-"), eq("device::bad"), retry.capture(), eq("device::good"), eq("0"));
        assertTrue(Long.parseLong(retry.getValue()) >= start + 500);
        assertTrue(Long.parseLong(retry.getValue()) <= System.currentTimeMillis() + 500);
        verify(cache).evict("good");
    }

    @Test
    void testDrainDueSilentlyHandlesRedisFail() {
        when(redisTemplate.execute(any(RedisScript.class), anyList(), anyString(), anyString(), anyString(), startsWith("~claim-")))
            .thenThrow(new RuntimeException("redis down"));
        assertDoesNotThrow(() -> eviction.drainDue(System.currentTimeMillis()));
    }
}
