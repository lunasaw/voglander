package io.github.lunasaw.voglander.manager.cache;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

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

    // 投递为整数毫秒。每批在同一 ZSet 临时保留一个无 :: 的 UUID 成员，旧消费者会忽略它。
    // 分数独占用于判定批内成员，UUID 防止分数复用后迟到的确认误伤新批次。
    @SuppressWarnings("rawtypes")
    private static final DefaultRedisScript<List> CLAIM_DUE = new DefaultRedisScript<>("""
        local limit = tonumber(ARGV[2])
        local now = tonumber(ARGV[3]) / 1000
        local items, expired = {}, {}
        local lastLease
        -- 先扫描再删除，避免分页偏移变化。多读过期标记，不抵扣业务条数，也不无限遍历队列。
        local size = limit * 2
        for page = 0, 7 do
            local due = redis.call('ZRANGEBYSCORE', KEYS[1], 0, ARGV[1], 'WITHSCORES', 'LIMIT', page * size, size)
            for i = 1, #due, 2 do
                local member, score = due[i], tonumber(due[i + 1])
                local pending = score == math.floor(score)
                if pending or score <= now then
                    if string.sub(member, 1, 7) == '~claim-' and not string.find(member, '::', 1, true) then
                        table.insert(expired, member)
                    elseif #items < limit then
                        table.insert(items, member)
                        lastLease = not pending and score
                    end
                end
            end
            -- 页尾可能还有与最后一个业务成员同分的过期标记。
            if #due < size * 2 or (#items == limit and lastLease ~= tonumber(due[#due])) then break end
        end
        if #expired > 0 then redis.call('ZREM', KEYS[1], unpack(expired)) end
        if #items == 0 then return {} end

        -- 同一微秒的其他领取者可能已占用首选分数。槽位全满时保留待处理成员供下次领取。
        for step = 0, limit - 1 do
            local lease = string.format('%.4f', now + 1000.0005 + step)
            if #redis.call('ZRANGEBYSCORE', KEYS[1], lease, lease, 'LIMIT', 0, 1) == 0 then
                if redis.call('ZADD', KEYS[1], 'NX', lease, ARGV[4]) == 0 then return {} end
                for _, member in ipairs(items) do redis.call('ZADD', KEYS[1], lease, member) end
                return {lease, unpack(items)}
            end
        end
        return {}
        """, List.class);

    // 同一脚本内核对并移除本批标记。新投递、已接管或已由旧消费者移除的条目均不再归本批。
    private static final DefaultRedisScript<Long> FINISH_BATCH = new DefaultRedisScript<>("""
        local leased = redis.call('ZRANGEBYSCORE', KEYS[1], ARGV[1], ARGV[1], 'LIMIT', 0, #ARGV / 2)
        local owned = {}
        for _, member in ipairs(leased) do owned[member] = true end
        if not owned[ARGV[2]] then return 0 end
        redis.call('ZREM', KEYS[1], ARGV[2])
        local finished = 0
        for i = 3, #ARGV, 2 do
            local member = ARGV[i]
            if owned[member] then
                if ARGV[i + 1] == '0' then
                    redis.call('ZREM', KEYS[1], member)
                else
                    redis.call('ZADD', KEYS[1], ARGV[i + 1], member)
                end
                finished = finished + 1
            end
        end
        return finished
        """, Long.class);

    private final StringRedisTemplate redisTemplate;
    private final CacheManager        cacheManager;

    /**
     * 一次同步缓存代理调用的回填窗口。查询耗时超过双删间隔时，写事务的两次清理
     * 可能都已结束。仅记录真正进入写入阶段的未命中，避免慢命中或已放弃的回填误删新值。
     */
    public static final class FillWindow<T> {
        private final long startedNanos = System.nanoTime();
        private boolean writing;
        private boolean queryFailed;
        private T selected;

        /** 缓存和数据库都可能抛出 QueryTimeoutException，记录实际失败位置及已读结果。 */
        public T load(Supplier<T> query) {
            try {
                selected = query.get();
                return selected;
            } catch (RuntimeException e) {
                queryFailed = true;
                throw e;
            }
        }

        public boolean queryFailed() {
            return queryFailed;
        }

        public T selected() {
            return selected;
        }

        /** 由 Cacheable 的 unless 表达式在序列化之前调用。 */
        public boolean beginWrite() {
            writing = !expired();
            return writing;
        }

        public boolean isLateWrite() {
            return writing && expired();
        }

        private boolean expired() {
            return System.nanoTime() - startedNanos >= TimeUnit.MILLISECONDS.toNanos(DELAY_MS);
        }
    }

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

    /** 按有界小批次领取。进程中断或确认丢失时，未确认条目在租期到期后可再次领取。 */
    @SuppressWarnings("unchecked")
    public void drainDue(long nowMs) {
        try {
            for (int batch = 0; batch < MAX_BATCHES_PER_TICK; batch++) {
                // 沿用投递端的时钟，不要求 Redis 额外开放 TIME 或启用特定的脚本复制方式。
                Instant clock = Instant.now();
                long micros = clock.getEpochSecond() * 1_000_000L + clock.getNano() / 1_000;
                String marker = "~claim-" + UUID.randomUUID();
                List<String> claimed = redisTemplate.execute(CLAIM_DUE, List.of(EVICT_QUEUE_KEY),
                    Long.toString(nowMs), Integer.toString(CLAIM_BATCH), Long.toString(micros), marker);
                if (claimed == null || claimed.size() <= 1) return;
                finishBatch(claimed, marker);
                if (claimed.size() - 1 < CLAIM_BATCH) return;
            }
        } catch (Exception e) {
            log.warn("drainDue Redis 故障，跳过本轮延迟 evict", e);
        }
    }

    private void finishBatch(List<String> claimed, String marker) {
        var results = new ArrayList<String>(claimed.size() * 2);
        results.add(claimed.get(0));
        results.add(marker);
        for (int i = 1; i < claimed.size(); i++) {
            String member = claimed.get(i);
            results.add(member);
            try {
                evictMember(member);
                results.add("0");
            } catch (RuntimeException e) {
                results.add(Long.toString(System.currentTimeMillis() + DELAY_MS));
                log.warn("二次缓存失效失败，将重试", e);
            }
        }
        redisTemplate.execute(FINISH_BATCH, List.of(EVICT_QUEUE_KEY), results.toArray());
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
