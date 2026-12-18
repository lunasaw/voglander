package io.github.lunasaw.voglander.service.live;

import java.nio.charset.StandardCharsets;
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
public class RedisLiveStreamRegistry implements LiveStreamRegistry.Establishment {

    private static final String                  PREFIX_SESSION         = "live:session:";
    private static final String                  PREFIX_REF             = "live:refcount:";
    private static final long                    DEFAULT_TTL_SEC        = 3600;

    /**
     * DECR 且不低于 0 的 Lua 脚本：先 DECR，若结果 &lt;0 则重置为 0。
     */
    private static final RedisScript<Long>       DECR_NOT_NEGATIVE      = RedisScript.of(
        "local v=redis.call('DECR',KEYS[1]) if v<0 then redis.call('SET',KEYS[1],'0') return 0 end return v",
        Long.class);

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
        local count = redis.call('INCR', KEYS[3])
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
        if redis.call('GET', KEYS[2]) == receipt.session then
            local function restore(key, snapshot)
                local value, expiry = snapshot[1], snapshot[2]
                if value and expiry == -1 then redis.call('SET', key, value)
                elseif value and expiry > now then redis.call('SET', key, value, 'PX', expiry - now)
                else redis.call('DEL', key) end
            end
            local ref = redis.call('GET', KEYS[3])
            if ref == receipt.applied and redis.call('GET', KEYS[1]) == ARGV[1] then
                restore(KEYS[2], receipt.old)
                restore(KEYS[3], receipt.ref)
                restore(KEYS[4], receipt.pending)
                restored = 1
            elseif ref and tonumber(ref) > 0 then
                local remaining = redis.call('DECR', KEYS[3])
                if remaining == 0 and not redis.call('GET', KEYS[4]) then
                    redis.call('SET', KEYS[4], '1', 'EX', ARGV[2])
                end
            end
        end
        -- A lost rollback reply must not turn shared ownership into permission to close.
        if restored == 0 then redis.call('SET', KEYS[5], 'shared', 'KEEPTTL')
        else redis.call('DEL', KEYS[5]) end
        return restored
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
        Long result = executeAcquire(ACQUIRE, streamId, attempt, fence,
            previous.encoded() == null ? "" : previous.encoded(), first == null ? "" : JSON.toJSONString(first),
            Long.toString(ttlSeconds));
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
            attemptKey(streamId, attempt));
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
        Long v = stringRedisTemplate.execute(DECR_NOT_NEGATIVE, List.of(PREFIX_REF + streamId));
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
        stringRedisTemplate.delete(List.of(PREFIX_SESSION + streamId, PREFIX_REF + streamId));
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
        stringRedisTemplate.expire(PREFIX_SESSION + streamId, ttlSeconds, TimeUnit.SECONDS);
        stringRedisTemplate.expire(PREFIX_REF + streamId, ttlSeconds, TimeUnit.SECONDS);
    }
}
