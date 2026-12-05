package io.github.lunasaw.voglander.manager.cache;

import java.util.List;

import org.springframework.cache.Cache;
import org.springframework.cache.CacheManager;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;

import lombok.extern.slf4j.Slf4j;

/**
 * 延迟双删（Phase 1）。
 * <p>
 * 写操作先立即 evict，再把 key 投入 Redis ZSet {@code cache:evict:delay}（score = now+500ms），
 * 由所有节点共消费的定时扫描器到点取出再 evict 一次，修 A4（JVM 定时器进程崩溃后脏读到 TTL）。
 * </p>
 * <p>member 格式：{@code cacheName::key}，分隔符双冒号避免 key 本身带单冒号时歧义。</p>
 *
 * @author luna
 */
@Slf4j
public class DelayedCacheEviction {

    public static final String EVICT_QUEUE_KEY = "cache:evict:delay";

    private static final long  DELAY_MS        = 500L;

    private static final String SEPARATOR = "::";
    private static final int CLAIM_BATCH = 128;
    private static final int MAX_BATCHES_PER_TICK = 8;

    // Claim only entries that are still due at execution time. No per-member round trip,
    // no race with another JVM claiming the same batch or a writer postponing a member.
    @SuppressWarnings("rawtypes")
    private static final DefaultRedisScript<List> CLAIM_DUE = new DefaultRedisScript<>("""
        local due = redis.call('ZRANGEBYSCORE', KEYS[1], 0, ARGV[1], 'LIMIT', 0, ARGV[2])
        if #due > 0 then redis.call('ZREM', KEYS[1], unpack(due)) end
        return due
        """, List.class);

    private final StringRedisTemplate redisTemplate;
    private final CacheManager        cacheManager;

    public DelayedCacheEviction(StringRedisTemplate redisTemplate, CacheManager cacheManager) {
        this.redisTemplate = redisTemplate;
        this.cacheManager = cacheManager;
    }

    /**
     * 将 (cacheName, key) 投入延迟队列，500ms 后由 {@link #drainDue} 消费。
     */
    public void scheduleEvict(String cacheName, String key) {
        try {
            String member = cacheName + SEPARATOR + key;
            double score = System.currentTimeMillis() + DELAY_MS;
            redisTemplate.opsForZSet().add(EVICT_QUEUE_KEY, member, score);
        } catch (Exception e) {
            log.warn("scheduleEvict 写入 Redis 失败（降级为无延迟）: cacheName={}, key={}", cacheName, key, e);
        }
    }

    /** 按有界小批次原子领取到期条目，避免定时线程被一批积压任务长时间占用。 */
    @SuppressWarnings("unchecked")
    public void drainDue(long nowMs) {
        try {
            for (int batch = 0; batch < MAX_BATCHES_PER_TICK; batch++) {
                List<String> due = redisTemplate.execute(CLAIM_DUE, List.of(EVICT_QUEUE_KEY),
                    Long.toString(nowMs), Integer.toString(CLAIM_BATCH));
                if (due == null || due.isEmpty()) return;
                for (String member : due) {
                    try {
                        evictMember(member);
                    } catch (RuntimeException e) {
                        retryEvict(member, e);
                    }
                }
                if (due.size() < CLAIM_BATCH) return;
            }
        } catch (Exception e) {
            log.warn("drainDue Redis 故障，跳过本轮延迟 evict", e);
        }
    }

    private void retryEvict(String member, RuntimeException error) {
        try {
            // Do not replace a newer request for the same member.
            redisTemplate.opsForZSet().addIfAbsent(EVICT_QUEUE_KEY, member, System.currentTimeMillis() + DELAY_MS);
        } catch (RuntimeException retryError) {
            error.addSuppressed(retryError);
        }
        log.warn("二次缓存失效失败: member={}", member, error);
    }

    private void evictMember(String member) {
        int sep = member.indexOf(SEPARATOR);
        if (sep <= 0) {
            return;
        }
        String cacheName = member.substring(0, sep);
        String key = member.substring(sep + SEPARATOR.length());
        Cache cache = cacheManager.getCache(cacheName);
        if (cache != null) {
            cache.evict(key);
            log.debug("延迟 evict: cache={}, key={}", cacheName, key);
        }
    }
}
