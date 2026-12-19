package io.github.lunasaw.voglander.service.live;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.connection.ReturnType;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

import com.alibaba.fastjson2.JSON;

import io.github.lunasaw.voglander.repository.cache.redis.RedisLockUtil.Fence;
import io.github.lunasaw.voglander.service.live.CaptureReferences.Receipt;

/**
 * 基于 Redis 的直播流注册中心实现。
 * <p>
 * 引用计数用 {@link StringRedisTemplate} 的原子 INCR/DECR（DECR 经 Lua 脚本保证不低于 0），
 * 会话快照以 FastJSON2 字符串存于 String 结构；首播就绪 future 为节点本地 {@link ConcurrentHashMap}，
 * 跨节点流就绪由 SSE/Pub-Sub 通道唤醒（本类只负责本地 future）。
 * </p>
 * <p>
 * 使用主 Redis-A（{@code stringRedisTemplate}），不混入 GB28181 invite 专用的 Redis-B。
 * </p>
 *
 * @author luna
 */
@Component
public class RedisLiveStreamRegistry implements CaptureReferences.Registry {

    private static final String                  PREFIX_SESSION         = "live:session:";
    private static final String                  PREFIX_REF             = "live:refcount:";
    private static final long                    DEFAULT_TTL_SEC        = 3600;

    /**
     * DECR 且不低于 0 的 Lua 脚本：先 DECR，若结果 &lt;0 则重置为 0。
     */
    private static final RedisScript<Long>       DECR_NOT_NEGATIVE      = RedisScript.of(
        """
        local owned = redis.call('HLEN', KEYS[2])
        local v = redis.call('DECR', KEYS[1])
        -- Only the last, unmatched stop needs to check for a durable recording holder.
        if v < owned and owned > 0 then
            for _, value in ipairs(redis.call('HVALS', KEYS[2])) do
                local ok, item = pcall(cjson.decode, value)
                if ok and type(item) == 'table' and type(item.owner) == 'table'
                    and item.owner.taskId == 'recording-plan' then return redis.call('INCR', KEYS[1]) end
            end
            -- An anonymous stop may have consumed a capture. Never charge a subsequent viewer for it.
            redis.call('DEL', KEYS[2], KEYS[3])
        end
        if v < 0 then redis.call('SET', KEYS[1], '0') return 0 end
        return v
        """, Long.class);

    private static final RedisScript<Long> KEEP_ALIVE = RedisScript.of("""
        redis.call('EXPIRE', KEYS[1], ARGV[1])
        redis.call('EXPIRE', KEYS[2], ARGV[1])
        if redis.call('EXPIRE', KEYS[3], ARGV[1]) == 1 then redis.call('EXPIRE', KEYS[4], ARGV[1]) end
        return 1
        """, Long.class);

    // A fresh HSCAN from zero every tick can starve orphans behind a page of permanently active borrowers.
    private static final RedisScript<List> CAPTURE_PAGE = RedisScript.of("""
        if redis.call('EXISTS', KEYS[1]) == 0 then return {} end
        local cursor = redis.call('GET', KEYS[2]) or '0'
        local page = redis.call('HSCAN', KEYS[1], cursor, 'COUNT', 32)
        local ttl = redis.call('PTTL', KEYS[1])
        if page[1] == '0' or ttl <= 0 then redis.call('DEL', KEYS[2])
        else redis.call('SET', KEYS[2], page[1], 'PX', ttl) end
        return page[2]
        """, List.class);

    private static final String PREFIX_PENDING = "live:pending_close:";
    private static final String PREFIX_ATTEMPT = "live:acquire:";

    private static final String REDIS_EXPIRATION = """
        local t = redis.call('TIME')
        local now = tonumber(t[1]) * 1000 + math.floor(tonumber(t[2]) / 1000)
        """;

    // All reads and the potentially failing INCR run before the remaining writes. The receipt
    // lets the caller undo a committed command even if its connection lost the reply.
    private static final RedisScript<Long> ACQUIRE = RedisScript.of(REDIS_EXPIRATION + """
        if redis.call('GET', KEYS[1]) ~= ARGV[1] then return -1 end
        local old = redis.call('GET', KEYS[2])
        if (old or '') ~= ARGV[2] then return -1 end
        local first = ARGV[3] ~= ''
        local session = first and ARGV[3] or old
        if not session then return -1 end
        local function snapshot(key)
            local value = redis.call('GET', key)
            local ttl = redis.call('PTTL', key)
            return {value, ttl >= 0 and now + ttl or ttl}
        end
        local receipt = {session=session, first=first, old=snapshot(KEYS[2]), ref=snapshot(KEYS[3]),
                         pending=snapshot(KEYS[4])}
        local owned = redis.call('HLEN', KEYS[6])
        if ARGV[5] ~= '' then
            if redis.call('HEXISTS', KEYS[6], ARGV[6]) == 1 then return -1 end
            receipt.capture = ARGV[5]
            receipt.acquisition = ARGV[6]
        end
        local count = redis.call('INCR', KEYS[3])
        if first or count <= owned then redis.call('DEL', KEYS[6], KEYS[7]) end
        if receipt.capture then redis.call('HSET', KEYS[6], ARGV[6], ARGV[5]) end
        if redis.call('EXPIRE', KEYS[6], ARGV[4]) == 1 then redis.call('EXPIRE', KEYS[7], ARGV[4]) end
        receipt.applied = redis.call('GET', KEYS[3])
        redis.call('SET', KEYS[5], cjson.encode(receipt), 'EX', ARGV[4])
        if first then redis.call('SET', KEYS[2], session) end
        redis.call('EXPIRE', KEYS[2], ARGV[4])
        redis.call('EXPIRE', KEYS[3], ARGV[4])
        redis.call('DEL', KEYS[4])
        return count
        """, Long.class);

    private static final RedisScript<Long> ROLLBACK = RedisScript.of(REDIS_EXPIRATION + """
        local saved = redis.call('GET', KEYS[5])
        if not saved then return 1 end
        if saved == 'shared' then return 0 end
        local restored = 0
        local receipt = cjson.decode(saved)
        if receipt.capture and redis.call('HGET', KEYS[6], receipt.acquisition) ~= receipt.capture then
            redis.call('SET', KEYS[5], 'shared', 'KEEPTTL')
            return 0
        end
        if redis.call('GET', KEYS[2]) == receipt.session then
            local function restore(key, snapshot)
                local value, expiry = snapshot[1], snapshot[2]
                if value and expiry == -1 then redis.call('SET', key, value)
                elseif value and expiry > now then redis.call('SET', key, value, 'PX', expiry - now)
                else redis.call('DEL', key) end
            end
            local ref = redis.call('GET', KEYS[3])
            local owned = redis.call('HLEN', KEYS[6])
            if ref == receipt.applied and redis.call('GET', KEYS[1]) == ARGV[1] then
                restore(KEYS[2], receipt.old)
                restore(KEYS[3], receipt.ref)
                restore(KEYS[4], receipt.pending)
                if owned > 0 then
                    local ttl = redis.call('PTTL', KEYS[2])
                    if ttl == -1 then redis.call('PERSIST', KEYS[6])
                    else redis.call('PEXPIRE', KEYS[6], ttl) end
                end
                restored = 1
            elseif ref and tonumber(ref) > 0 then
                local remaining = redis.call('DECR', KEYS[3])
                if remaining == 0 and not redis.call('GET', KEYS[4]) then
                    redis.call('SET', KEYS[4], '1', 'EX', ARGV[2])
                end
            end
            if receipt.capture then redis.call('HDEL', KEYS[6], receipt.acquisition) end
            if owned > 0 and redis.call('HLEN', KEYS[6]) > tonumber(redis.call('GET', KEYS[3]) or '0') then
                redis.call('DEL', KEYS[6])
            end
            if owned > 0 and redis.call('EXISTS', KEYS[6]) == 0 then redis.call('DEL', KEYS[7]) end
        end
        -- A lost rollback reply must not turn shared ownership into permission to close.
        if restored == 0 then redis.call('SET', KEYS[5], 'shared', 'KEEPTTL')
        else redis.call('DEL', KEYS[5]) end
        return restored
        """, Long.class);

    private static final RedisScript<Long> RELEASE_CAPTURE = RedisScript.of("""
        if redis.call('GET', KEYS[1]) ~= ARGV[1] or redis.call('GET', KEYS[2]) ~= ARGV[2]
            or redis.call('HGET', KEYS[6], ARGV[4]) ~= ARGV[3] then return -1 end
        local count = redis.call('GET', KEYS[3])
        if not count or not string.match(count, '^[1-9]%d*$')
            or tonumber(count) < redis.call('HLEN', KEYS[6]) then return -1 end
        local remaining = redis.call('DECR', KEYS[3])
        redis.call('HDEL', KEYS[6], ARGV[4])
        if redis.call('EXISTS', KEYS[6]) == 0 then redis.call('DEL', KEYS[7]) end
        -- The acquiring process may have died before forgetting its compensating receipt.
        redis.call('SET', KEYS[5], 'shared', 'XX', 'KEEPTTL')
        if remaining == 0 then
            redis.call('SET', KEYS[4], '1', 'EX', ARGV[6])
        else
            redis.call('DEL', KEYS[4])
            redis.call('EXPIRE', KEYS[2], ARGV[5])
            redis.call('EXPIRE', KEYS[3], ARGV[5])
            if redis.call('EXPIRE', KEYS[6], ARGV[5]) == 1 then redis.call('EXPIRE', KEYS[7], ARGV[5]) end
        end
        return remaining
        """, Long.class);

    @Autowired
    private StringRedisTemplate                  stringRedisTemplate;

    private record ReadyWaiter(String serverId, String app, CompletableFuture<Void> future) {}

    private final ConcurrentHashMap<String, ReadyWaiter> localFutures = new ConcurrentHashMap<>();

    @Override
    public Snapshot getSnapshot(String streamId) {
        String json = stringRedisTemplate.opsForValue().get(PREFIX_SESSION + streamId);
        return new Snapshot(json == null ? null : JSON.parseObject(json, LiveSessionInfo.class), json);
    }

    @Override
    public long acquire(String streamId, Snapshot previous, LiveSessionInfo first, String attempt, Fence fence, long ttlSeconds) {
        return acquire(streamId, previous, first, attempt, fence, ttlSeconds, "");
    }

    @Override
    public long acquireCapture(Receipt receipt, Snapshot previous, LiveSessionInfo first, Fence fence, long ttl) {
        return acquire(receipt.streamId(), previous, first, receipt.acquisition(), fence, ttl, JSON.toJSONString(receipt));
    }

    private long acquire(String streamId, Snapshot previous, LiveSessionInfo first, String attempt, Fence fence,
                         long ttlSeconds, String capture) {
        Long result = executeAcquire(ACQUIRE, streamId, attempt, fence,
            previous.encoded() == null ? "" : previous.encoded(), first == null ? "" : JSON.toJSONString(first),
            Long.toString(ttlSeconds), capture, attempt);
        return result == null ? -1 : result;
    }

    @Override
    public Receipt findReceipt(String streamId, String acquisition) {
        // The maintenance cursor only visits one page. Absence there cannot prove a release.
        Object value = stringRedisTemplate.opsForHash().get(captureKey(streamId), acquisition);
        if (value == null) return null;
        Receipt receipt = JSON.parseObject((String) value, Receipt.class);
        if (receipt == null || !acquisition.equals(receipt.acquisition()) || !streamId.equals(receipt.streamId())) {
            throw new IllegalStateException("录像持有凭据不匹配");
        }
        return receipt;
    }

    @Override
    public List<Receipt> captures(String streamId) {
        List<Receipt> receipts = new ArrayList<>();
        var page = stringRedisTemplate.execute(CAPTURE_PAGE, List.of(captureKey(streamId), cursorKey(streamId)));
        if (page == null) return receipts;
        // COUNT is a hint. Consume the entire page, including compact hashes returned in a single pass.
        for (int i = 0; i + 1 < page.size(); i += 2) {
            if (!(page.get(i + 1) instanceof String value)) continue;
            try {
                Receipt receipt = JSON.parseObject(value, Receipt.class);
                if (receipt != null && StringUtils.hasText(receipt.acquisition()) && receipt.acquisition().equals(page.get(i))
                    && streamId.equals(receipt.streamId())) receipts.add(receipt);
            } catch (com.alibaba.fastjson2.JSONException ignored) {
                // Unknown evidence never authorizes decrementing the counter.
            }
        }
        return receipts;
    }

    @Override
    public long releaseCapture(Receipt receipt, Snapshot current, Fence fence, long ttl, int pendingSeconds) {
        Long result = executeAcquire(RELEASE_CAPTURE, receipt.streamId(), receipt.acquisition(), fence,
            current.encoded(), JSON.toJSONString(receipt), receipt.acquisition(), Long.toString(ttl), Integer.toString(pendingSeconds));
        return result == null ? -1 : result;
    }

    @Override
    public boolean rollbackAcquire(String streamId, String attempt, Fence fence, int pendingCloseSeconds) {
        return Long.valueOf(1).equals(executeAcquire(ROLLBACK, streamId, attempt, fence, Integer.toString(pendingCloseSeconds)));
    }

    @Override
    public void forgetAcquire(String streamId, String attempt) {
        stringRedisTemplate.delete(attemptKey(streamId, attempt));
    }

    private Long executeAcquire(RedisScript<Long> script, String streamId, String attempt, Fence fence, String... values) {
        // The lock can use a different key serializer from the live registry, even on the same Redis database.
        List<String> keys = List.of(PREFIX_SESSION + streamId, PREFIX_REF + streamId, PREFIX_PENDING + streamId,
            attemptKey(streamId, attempt), captureKey(streamId), cursorKey(streamId));
        int keyCount = keys.size() + 1;
        byte[][] arguments = new byte[keyCount + values.length + 1][];
        arguments[0] = fence.key();
        for (int i = 0; i < keys.size(); i++) {
            arguments[i + 1] = stringRedisTemplate.getStringSerializer().serialize(keys.get(i));
        }
        arguments[keyCount] = fence.owner();
        for (int i = 0; i < values.length; i++) {
            arguments[keyCount + 1 + i] = stringRedisTemplate.getStringSerializer().serialize(values[i]);
        }
        byte[] command = script.getScriptAsString().getBytes(StandardCharsets.UTF_8);
        return stringRedisTemplate.execute((RedisCallback<Long>) connection ->
            connection.scriptingCommands().eval(command, ReturnType.INTEGER, keyCount, arguments));
    }

    private String cursorKey(String streamId) {
        return captureKey(streamId) + ":cursor";
    }

    private String captureKey(String streamId) {
        return PREFIX_ATTEMPT + streamId + ":captures-v1";
    }

    private String attemptKey(String streamId, String attempt) {
        return PREFIX_ATTEMPT + streamId + ":" + attempt;
    }

    @Override
    public void cancelFuture(String streamId, CompletableFuture<Void> future) {
        future.cancel(false);
        ReadyWaiter waiter = localFutures.get(streamId);
        if (waiter != null && waiter.future() == future) {
            localFutures.remove(streamId, waiter);
        }
    }

    @Override
    public long incRef(String streamId) {
        Long v = stringRedisTemplate.opsForValue().increment(PREFIX_REF + streamId);
        return v == null ? 0 : v;
    }

    @Override
    public long decRef(String streamId) {
        Long v = stringRedisTemplate.execute(DECR_NOT_NEGATIVE, List.of(PREFIX_REF + streamId, captureKey(streamId), cursorKey(streamId)));
        return v == null ? 0 : v;
    }

    @Override
    public long getRef(String streamId) {
        String v = stringRedisTemplate.opsForValue().get(PREFIX_REF + streamId);
        if (v == null) {
            return 0;
        }
        try {
            return Long.parseLong(v);
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    @Override
    public void putSession(String streamId, LiveSessionInfo info) {
        String json = JSON.toJSONString(info);
        stringRedisTemplate.opsForValue().set(PREFIX_SESSION + streamId, json, DEFAULT_TTL_SEC, TimeUnit.SECONDS);
    }

    @Override
    public LiveSessionInfo getSession(String streamId) {
        return getSnapshot(streamId).info();
    }

    @Override
    public void remove(String streamId) {
        stringRedisTemplate.delete(List.of(PREFIX_SESSION + streamId, PREFIX_REF + streamId, captureKey(streamId), cursorKey(streamId)));
        localFutures.remove(streamId);
    }

    @Override
    public void registerFuture(String streamId, String serverId, String app, CompletableFuture<Void> future) {
        ReadyWaiter waiter = new ReadyWaiter(serverId, app, future);
        localFutures.put(streamId, waiter);
        future.whenComplete((unused, error) -> localFutures.remove(streamId, waiter));
    }

    @Override
    public void completeFuture(String streamId) {
        ReadyWaiter waiter = localFutures.remove(streamId);
        if (waiter != null) {
            waiter.future().complete(null);
        }
    }

    @Override
    public boolean completeFromHook(String streamId, String serverId, String app) {
        if (!StringUtils.hasText(streamId) || !StringUtils.hasText(serverId) || !StringUtils.hasText(app)) {
            return false;
        }
        ReadyWaiter waiter = localFutures.get(streamId);
        if (waiter == null || !serverId.equals(waiter.serverId()) || !app.equals(waiter.app())) {
            return false;
        }
        if (waiter.future() instanceof ReadyFuture ready && ready.requiresSourceVerification()) {
            // A hook carries the stream name across retries. The current attempt verifies media independently.
            return ready.signalHook();
        }
        if (!localFutures.remove(streamId, waiter)) {
            return false;
        }
        return waiter.future() instanceof ReadyFuture ready ? ready.confirmFromHook() : waiter.future().complete(null);
    }

    @Override
    public void keepAlive(String streamId, long ttlSeconds) {
        stringRedisTemplate.execute(KEEP_ALIVE, List.of(PREFIX_SESSION + streamId, PREFIX_REF + streamId,
            captureKey(streamId), cursorKey(streamId)), Long.toString(ttlSeconds));
    }
}
