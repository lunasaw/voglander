package io.github.lunasaw.voglander.repository.cache.redis;

import static java.nio.charset.StandardCharsets.UTF_8;

import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.Collections;
import java.util.concurrent.CompletionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.data.redis.connection.ReactiveRedisConnection;
import org.springframework.data.redis.connection.ReactiveRedisConnectionFactory;
import org.springframework.data.redis.connection.ReactiveScriptingCommands;
import org.springframework.data.redis.connection.ReturnType;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.stereotype.Component;

import reactor.core.publisher.Mono;

/**
 * redis分布式锁服务类
 * 采用LUA脚本实现，保证加锁、解锁操作原子性
 * 
 * @author luna
 */
@Component
public class RedisLockUtils {

    private static final Logger log = LoggerFactory.getLogger(RedisLockUtils.class);

    /**
     * 分布式锁过期时间，单位秒
     */
    private static final Long   DEFAULT_LOCK_EXPIRE_TIME = 60L;

    // Route both scripts by the original key so both timestamps come from the same Redis primary.
    private static final String REDIS_TIME = """
        local t = redis.call('TIME')
        local now = t[1] * 1000000 + t[2]
        """;
    private static final String ACQUIRE_BEFORE_DEADLINE = REDIS_TIME + """
        if now >= tonumber(ARGV[3]) then return -1 end
        if redis.call('SET', KEYS[1], ARGV[1], 'NX', 'EX', ARGV[2]) then return 1 end
        return 0
        """;

    @Autowired
    private StringRedisTemplate stringRedisTemplate;

    /**
     * 尝试在指定时间内加锁
     * 
     * @param key
     * @param value
     * @param timeout 锁等待时间
     * @return
     */
    public boolean tryLock(String key, String value, Duration timeout) {
        long waitMills = timeout.toMillis();
        long currentTimeMillis = System.currentTimeMillis();
        do {
            if (Thread.currentThread().isInterrupted()) {
                return false;
            }
            boolean acquired;
            try {
                acquired = tryOnce(key, value);
            } catch (DataAccessException failure) {
                boolean interruptedTimeout = failure instanceof QueryTimeoutException && Thread.currentThread().isInterrupted();
                if (!interruptedTimeout && !failure.contains(InterruptedException.class)) {
                    throw failure;
                }
                // Both connection setup and command execution can wrap interruption without confirming ownership.
                Thread.currentThread().interrupt();
                return false;
            }
            if (acquired) {
                // Lettuce also cancels a cleanup command if its caller is already interrupted.
                if (Thread.interrupted()) {
                    try {
                        releaseLock(key, value);
                    } catch (RuntimeException failure) {
                        log.warn("中断后释放锁失败: key={}", key, failure);
                    } finally {
                        Thread.currentThread().interrupt();
                    }
                    return false;
                }
                return true;
            }
            try {
                Thread.sleep(10L);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            }
        } while (System.currentTimeMillis() < currentTimeMillis + waitMills);
        return false;
    }

    /**
     * Cancelling a synchronous Lettuce wait does not revoke an already dispatched command.
     * Wait for this attempt's bounded result without cancelling it. join preserves interruption,
     * so tryLock can release a confirmed acquisition before reporting cancellation.
     */
    private boolean tryOnce(String key, String value) {
        if (!(stringRedisTemplate.getConnectionFactory() instanceof LettuceConnectionFactory factory)) {
            return lock(key, value, DEFAULT_LOCK_EXPIRE_TIME);
        }
        var serializer = stringRedisTemplate.getStringSerializer();
        var keyBytes = ByteBuffer.wrap(serializer.serialize(key));
        var valueBytes = ByteBuffer.wrap(serializer.serialize(value));
        ReactiveRedisConnectionFactory connections = factory;
        Duration commandTimeout = factory.getClientConfiguration().getCommandTimeout();
        var result = Mono.usingWhen(Mono.fromSupplier(connections::getReactiveConnection),
            connection -> acquireBeforeDeadline(connection.scriptingCommands(), keyBytes, valueBytes, commandTimeout),
            ReactiveRedisConnection::closeLater);
        try {
            return result.toFuture().join();
        } catch (CompletionException failure) {
            if (failure.getCause() instanceof TimeoutException timeout) {
                throw new QueryTimeoutException("Redis command timed out", timeout);
            }
            if (failure.getCause() instanceof RuntimeException cause) throw cause;
            throw failure;
        }
    }

    private Mono<Boolean> acquireBeforeDeadline(ReactiveScriptingCommands scripts, ByteBuffer key, ByteBuffer value,
                                                Duration commandTimeout) {
        // Lettuce owns connection establishment. Both commands share one timeout once the connection is ready.
        var clock = scripts.<Long>eval(UTF_8.encode(REDIS_TIME + "return now"), ReturnType.INTEGER, 1, key.duplicate());
        long deadlineNanos = System.nanoTime() + commandTimeout.toNanos();
        return clock.single().flatMap(serverMicros -> {
            // Subtract the full sampling round trip. A delayed write must be rejected by Redis
            // even if this client has already timed out and stopped listening for its reply.
            long remainingMicros = TimeUnit.NANOSECONDS.toMicros(deadlineNanos - System.nanoTime());
            if (remainingMicros <= 0) {
                return Mono.error(new QueryTimeoutException("Redis command timed out"));
            }
            var expires = UTF_8.encode(Long.toString(serverMicros + remainingMicros));
            return scripts.<Long>eval(UTF_8.encode(ACQUIRE_BEFORE_DEADLINE), ReturnType.INTEGER, 1,
                key, value, UTF_8.encode(DEFAULT_LOCK_EXPIRE_TIME.toString()), expires).single();
        }).map(status -> {
            if (status == -1L) {
                throw new QueryTimeoutException("Redis command timed out");
            }
            return status == 1L;
        }).timeout(commandTimeout);
    }

    /**
     * 直接加锁
     * 
     * @param key
     * @param value
     * @param expire
     * @return
     */
    public boolean lock(String key, String value, Long expire) {
        String luaScript = "if redis.call('setnx', KEYS[1], ARGV[1]) == 1 then return redis.call('expire', KEYS[1], ARGV[2]) else return 0 end";
        RedisScript<Long> redisScript = new DefaultRedisScript<>(luaScript, Long.class);
        Long result = stringRedisTemplate.execute(redisScript, Collections.singletonList(key), value, String.valueOf(expire));
        return result != null && result.equals(1L);
    }

    /**
     * 释放锁
     * 
     * @param key
     * @param value
     * @return
     */
    public boolean releaseLock(String key, String value) {
        RedisScript<Long> redisScript = new DefaultRedisScript<>(RedisLockUtil.UNLOCK_SCRIPT, Long.class);
        Long result = stringRedisTemplate.execute(redisScript, Collections.singletonList(key), value);
        return result != null && result.equals(1L);
    }
}
