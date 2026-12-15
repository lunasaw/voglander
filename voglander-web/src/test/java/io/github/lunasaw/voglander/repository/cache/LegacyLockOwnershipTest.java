package io.github.lunasaw.voglander.repository.cache;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.util.ReflectionTestUtils.setField;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.RedisSystemException;
import org.springframework.data.redis.connection.ReactiveRedisConnectionFactory;
import org.springframework.data.redis.connection.ReturnType;
import org.springframework.data.redis.connection.lettuce.LettuceClientConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionTemplate;
import org.sqlite.SQLiteDataSource;

import com.luna.common.exception.BaseException;

import io.github.lunasaw.voglander.common.exception.ServiceException;
import io.github.lunasaw.voglander.common.exception.ServiceExceptionEnum;
import io.github.lunasaw.voglander.repository.cache.redis.RedisCache;
import io.github.lunasaw.voglander.repository.cache.redis.RedisLockUtil;
import io.github.lunasaw.voglander.repository.cache.redis.RedisLockUtils;
import io.github.lunasaw.voglander.repository.manager.CallbackHandler;
import io.github.lunasaw.voglander.repository.manager.ConcurrentProcessHelper;
import io.lettuce.core.RedisConnectionException;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

class LegacyLockOwnershipTest {
    private static final String KEY = "fixture:legacy:lock";
    private static final String EXISTING_OWNER = "existing-owner";
    private static final String SUCCESSOR = "successor";
    private static final String WAITING_OWNER = "waiting-owner";

    @TempDir
    Path directory;

    private final AtomicReference<String> owner = new AtomicReference<>();
    private final RedisCache cache = mock(RedisCache.class);
    private final ConcurrentProcessHelper helper = new ConcurrentProcessHelper();
    private JdbcTemplate jdbc;
    private TransactionTemplate transactions;

    @BeforeEach
    void installStorage() {
        var source = new SQLiteDataSource();
        source.setUrl("jdbc:sqlite:" + directory.resolve("legacy-lock.db"));
        jdbc = new JdbcTemplate(source);
        jdbc.execute("CREATE TABLE fixture (id INTEGER PRIMARY KEY)");
        transactions = new TransactionTemplate(new DataSourceTransactionManager(source));

        when(cache.setCacheObjectIfAbsent(eq(KEY), anyString(), eq(ConcurrentProcessHelper.UNIQ_CACHE_TIME), eq(SECONDS)))
            .thenAnswer(call -> owner.compareAndSet(null, call.getArgument(1)));
        when(cache.deleteKey(KEY)).thenAnswer(call -> owner.getAndSet(null) != null);
        when(cache.executeLuaScript(anyString(), eq(List.of(KEY)), anyString())).thenAnswer(call -> {
            String current = owner.get();
            return current != null && current.equals(call.getArgument(2)) && owner.compareAndSet(current, null) ? 1L : 0L;
        });

        var locks = new RedisLockUtil();
        setField(locks, "redisCache", cache);
        setField(helper, "locks", locks);
        setField(helper, "transactionTemplate", transactions);
    }

    @Test
    void callbackLeavesOtherOwnersLockOnContention() {
        CallbackHandler callback = mock(CallbackHandler.class);
        assertContended(() -> helper.process(KEY, callback), callback);
    }

    @Test
    void transactionCallbackLeavesOtherOwnersLockOnContention() {
        @SuppressWarnings("unchecked")
        TransactionCallback<Boolean> callback = mock(TransactionCallback.class);
        assertContended(() -> helper.process(KEY, callback), callback);
        assertEquals(0, rowCount());
    }

    @Test
    void callbackAcquiresAndReleasesItsOwnLock() {
        helper.process(KEY, () -> {
            assertNotNull(owner.get());
            return true;
        });
        verifyAcquisition();
        assertNull(owner.get());
    }

    @Test
    void transactionCallbackAcquiresAndReleasesItsOwnLock() {
        helper.process(KEY, status -> {
            assertNotNull(owner.get());
            jdbc.update("INSERT INTO fixture VALUES (1)");
            return true;
        });
        verifyAcquisition();
        assertNull(owner.get());
        assertEquals(1, rowCount());
    }

    @Test
    void callbackCannotReleaseASuccessor() {
        helper.process(KEY, () -> {
            assertNotNull(owner.get());
            owner.set(SUCCESSOR);
            return true;
        });
        assertEquals(SUCCESSOR, owner.get());
    }

    @Test
    void transactionCallbackCannotReleaseASuccessor() {
        helper.process(KEY, status -> {
            assertNotNull(owner.get());
            owner.set(SUCCESSOR);
            jdbc.update("INSERT INTO fixture VALUES (1)");
            return true;
        });
        assertEquals(SUCCESSOR, owner.get());
        assertEquals(1, rowCount());
    }

    @Test
    void callbackExceptionPreservesSystemErrorAndReleasesLock() {
        var error = assertThrows(BaseException.class, () -> helper.process(KEY, () -> {
            assertNotNull(owner.get());
            throw new IllegalStateException("fixture callback failure");
        }));
        assertSame(BaseException.SYSTEM_ERROR, error);
        assertNull(owner.get());
    }

    @Test
    void transactionCallbackExceptionRollsBackAndReleasesLock() {
        var error = assertThrows(BaseException.class, () -> helper.process(KEY, status -> {
            assertNotNull(owner.get());
            jdbc.update("INSERT INTO fixture VALUES (1)");
            throw new IllegalStateException("fixture transaction failure");
        }));
        assertSame(BaseException.SYSTEM_ERROR, error);
        assertNull(owner.get());
        assertEquals(0, rowCount());
    }

    @Test
    void callbackKeepsLockUntilExistingTransactionCommits() {
        assertOuterTransaction(false, false);
    }

    @Test
    void callbackKeepsLockUntilExistingTransactionRollsBack() {
        assertOuterTransaction(false, true);
    }

    @Test
    void transactionCallbackKeepsLockUntilExistingTransactionCommits() {
        assertOuterTransaction(true, false);
    }

    @Test
    void transactionCallbackKeepsLockUntilExistingTransactionRollsBack() {
        assertOuterTransaction(true, true);
    }

    @Test
    void interruptedRedisCommandEndsAcquisitionWithoutGuessingOwnership() {
        var template = mock(StringRedisTemplate.class);
        var legacy = new RedisLockUtils();
        setField(legacy, "stringRedisTemplate", template);
        var cause = new IllegalStateException("command interrupted", new InterruptedException());
        when(template.execute(any(RedisScript.class), eq(List.of(KEY)), eq(WAITING_OWNER), eq("60")))
            .thenThrow(new RedisSystemException("Redis command interrupted", cause));

        try {
            assertFalse(legacy.tryLock(KEY, WAITING_OWNER, Duration.ofSeconds(1)));
            assertTrue(Thread.currentThread().isInterrupted());
            verify(template).execute(any(RedisScript.class), eq(List.of(KEY)), eq(WAITING_OWNER), eq("60"));
            verify(template).getConnectionFactory();
            org.mockito.Mockito.verifyNoMoreInteractions(template);
        } finally {
            Thread.interrupted();
        }
    }

    @Test
    void redisFailureUnrelatedToInterruptionRemainsVisible() {
        var template = mock(StringRedisTemplate.class);
        var legacy = new RedisLockUtils();
        setField(legacy, "stringRedisTemplate", template);
        var failure = new RedisSystemException("command failed", new IllegalStateException());
        when(template.execute(any(RedisScript.class), eq(List.of(KEY)), eq(WAITING_OWNER), eq("60")))
            .thenThrow(failure);

        assertSame(failure, assertThrows(RedisSystemException.class,
            () -> legacy.tryLock(KEY, WAITING_OWNER, Duration.ofSeconds(1))));
        assertFalse(Thread.currentThread().isInterrupted());
    }

    @Test
    void interruptedColdConnectionStopsWithoutRetryOrRelease() {
        var factory = mock(LettuceConnectionFactory.class);
        var cause = new RedisConnectionException("connect interrupted", new InterruptedException());
        var legacy = failingConnection(factory, new RedisConnectionFailureException("connection failed", cause), false);

        try {
            assertFalse(legacy.tryLock(KEY, WAITING_OWNER, Duration.ofSeconds(1)));
            assertTrue(Thread.currentThread().isInterrupted());
            verify(factory).getReactiveConnection();
            verify(factory, never()).getConnection();
        } finally {
            Thread.interrupted();
        }
    }

    @Test
    void unrelatedColdConnectionFailureRemainsVisible() {
        var factory = mock(LettuceConnectionFactory.class);
        var failure = new RedisConnectionFailureException("connection failed", new RedisConnectionException("refused"));
        var legacy = failingConnection(factory, failure, false);

        assertSame(failure, assertThrows(RedisConnectionFailureException.class,
            () -> legacy.tryLock(KEY, WAITING_OWNER, Duration.ofSeconds(1))));
        assertFalse(Thread.currentThread().isInterrupted());
        verify(factory).getReactiveConnection();
        verify(factory, never()).getConnection();
    }

    @Test
    void interruptedTimeoutStopsWithoutRetryOrRelease() {
        var factory = mock(LettuceConnectionFactory.class);
        var legacy = failingConnection(factory, new QueryTimeoutException("command timed out"), true);

        try {
            assertFalse(legacy.tryLock(KEY, WAITING_OWNER, Duration.ofSeconds(1)));
            assertTrue(Thread.currentThread().isInterrupted());
            verify(factory).getReactiveConnection();
            verify(factory, never()).getConnection();
        } finally {
            Thread.interrupted();
        }
    }

    @Test
    void ordinaryTimeoutIsNotContentionOrCancellation() {
        var factory = mock(LettuceConnectionFactory.class);
        var failure = new QueryTimeoutException("command timed out");
        var legacy = failingConnection(factory, failure, false);

        assertSame(failure, assertThrows(QueryTimeoutException.class,
            () -> legacy.tryLock(KEY, WAITING_OWNER, Duration.ofSeconds(1))));
        assertFalse(Thread.currentThread().isInterrupted());
        verify(factory).getReactiveConnection();
        verify(factory, never()).getConnection();
    }

    @Test
    void interruptFlagAloneDoesNotHideAnUnrelatedFailure() {
        var factory = mock(LettuceConnectionFactory.class);
        var failure = new RedisConnectionFailureException("connection refused");
        var legacy = failingConnection(factory, failure, true);

        try {
            assertSame(failure, assertThrows(RedisConnectionFailureException.class,
                () -> legacy.tryLock(KEY, WAITING_OWNER, Duration.ofSeconds(1))));
            assertTrue(Thread.currentThread().isInterrupted());
            verify(factory).getReactiveConnection();
            verify(factory, never()).getConnection();
        } finally {
            Thread.interrupted();
        }
    }

    private RedisLockUtils failingConnection(LettuceConnectionFactory factory, RuntimeException failure, boolean interrupt) {
        when(factory.getClientConfiguration()).thenReturn(LettuceClientConfiguration.defaultConfiguration());
        when(factory.getReactiveConnection()).thenAnswer(call -> {
            if (interrupt) {
                Thread.currentThread().interrupt();
            }
            throw failure;
        });
        var legacy = new RedisLockUtils();
        setField(legacy, "stringRedisTemplate", new StringRedisTemplate(factory));
        return legacy;
    }

    @Test
    void expiredWriteUsesRedisClockAndIsNotRetriedAsContention() {
        var factory = mock(LettuceConnectionFactory.class, RETURNS_DEEP_STUBS);
        var timeout = Duration.ofSeconds(3);
        when(factory.getClientConfiguration()).thenReturn(LettuceClientConfiguration.builder().commandTimeout(timeout).build());
        var connection = ((ReactiveRedisConnectionFactory) factory).getReactiveConnection();
        when(connection.closeLater()).thenReturn(Mono.empty());
        when(connection.stringCommands().set(any(), any(), any(), any())).thenReturn(Mono.just(true));
        var scripts = connection.scriptingCommands();
        var calls = new AtomicInteger();
        long serverMicros = 42_000_000L;
        when(scripts.<Long>eval(any(ByteBuffer.class), eq(ReturnType.INTEGER), eq(1), any(ByteBuffer[].class)))
            .thenAnswer(call -> {
                var args = (ByteBuffer[]) call.getRawArguments()[3];
                assertEquals(StandardCharsets.UTF_8.encode(KEY), args[0]);
                if (calls.incrementAndGet() == 1) {
                    assertEquals(1, args.length);
                    return Flux.just(serverMicros);
                }
                assertEquals(4, args.length);
                assertEquals(StandardCharsets.UTF_8.encode(WAITING_OWNER), args[1]);
                assertEquals(StandardCharsets.UTF_8.encode("60"), args[2]);
                long deadline = Long.parseLong(StandardCharsets.UTF_8.decode(args[3]).toString());
                assertTrue(deadline > serverMicros && deadline <= serverMicros + timeout.toNanos() / 1000);
                return Flux.just(-1L);
            });
        var legacy = new RedisLockUtils();
        setField(legacy, "stringRedisTemplate", new StringRedisTemplate(factory));

        assertThrows(QueryTimeoutException.class, () -> legacy.tryLock(KEY, WAITING_OWNER, Duration.ofSeconds(1)));
        assertEquals(2, calls.get());
        verify(factory, never()).getConnection();
    }

    @Test
    void knownAcquisitionAfterCancellationReleasesBeforeRestoringInterrupt() {
        var released = new AtomicReference<String>();
        var legacy = new RedisLockUtils() {
            @Override
            public boolean lock(String key, String value, Long expire) {
                Thread.currentThread().interrupt();
                return true;
            }

            @Override
            public boolean releaseLock(String key, String value) {
                assertFalse(Thread.currentThread().isInterrupted(), "Redis cleanup needs a usable thread");
                assertEquals(KEY, key);
                return released.compareAndSet(null, value);
            }
        };
        setField(legacy, "stringRedisTemplate", mock(StringRedisTemplate.class));
        try {
            assertFalse(legacy.tryLock(KEY, WAITING_OWNER, Duration.ofSeconds(1)));
            assertEquals(WAITING_OWNER, released.get());
            assertTrue(Thread.currentThread().isInterrupted());
        } finally {
            Thread.interrupted();
        }
    }

    @Test
    void pluralLockStopsRetryingAfterInterruptionAndPreservesFlag() throws Exception {
        var template = mock(StringRedisTemplate.class);
        var legacy = new RedisLockUtils();
        setField(legacy, "stringRedisTemplate", template);
        var enteredRedis = new CountDownLatch(1);
        var returnFirstAttempt = new Semaphore(0);
        var calls = new AtomicInteger();
        var worker = new AtomicReference<Thread>();

        when(template.execute(any(RedisScript.class), eq(List.of(KEY)), eq(WAITING_OWNER), eq("60")))
            .thenAnswer(call -> {
                if (calls.incrementAndGet() == 1) {
                    enteredRedis.countDown();
                    returnFirstAttempt.acquireUninterruptibly();
                    return 0L;
                }
                return 1L;
            });

        var executor = Executors.newSingleThreadExecutor();
        try {
            var result = executor.submit(() -> {
                worker.set(Thread.currentThread());
                boolean acquired = legacy.tryLock(KEY, WAITING_OWNER, Duration.ofSeconds(30));
                return new InterruptedAttempt(acquired, Thread.currentThread().isInterrupted());
            });
            assertTrue(enteredRedis.await(5, SECONDS), "worker did not enter the first Redis command");
            worker.get().interrupt();
            returnFirstAttempt.release();

            InterruptedAttempt attempt = result.get(5, SECONDS);
            assertAll(
                () -> assertFalse(attempt.acquired(), "cancelled waiter must not acquire the next lease"),
                () -> assertTrue(attempt.interrupted(), "cancelled waiter must retain its interrupt flag"),
                () -> assertEquals(1, calls.get(), "cancelled waiter must not issue another Redis command"));
        } finally {
            returnFirstAttempt.release();
            executor.shutdownNow();
            assertTrue(executor.awaitTermination(5, SECONDS), "worker did not terminate");
        }
    }

    private void assertContended(Executable action, Object callback) {
        owner.set(EXISTING_OWNER);
        var error = assertThrows(ServiceException.class, action);
        assertAll(
            () -> assertEquals(ServiceExceptionEnum.BIZ_KEY_ALREADY_PROCESSED_ERROR.getCode(), error.getCode()),
            () -> assertEquals(ServiceExceptionEnum.BIZ_KEY_ALREADY_PROCESSED_ERROR.getMessage(), error.getMessage()),
            () -> assertEquals(EXISTING_OWNER, owner.get(), "the existing owner must keep its key"),
            () -> verifyNoInteractions(callback),
            () -> verify(cache, never()).deleteKey(KEY),
            () -> verify(cache, never()).executeLuaScript(anyString(), eq(List.of(KEY)), anyString()),
            this::verifyAcquisition);
    }

    private void verifyAcquisition() {
        verify(cache).setCacheObjectIfAbsent(eq(KEY), anyString(), eq(ConcurrentProcessHelper.UNIQ_CACHE_TIME), eq(SECONDS));
    }

    private void assertOuterTransaction(boolean transactionCallback, boolean rollback) {
        var duringCallback = new AtomicReference<String>();
        var afterCallback = new AtomicReference<String>();
        transactions.executeWithoutResult(status -> {
            CallbackHandler save = () -> {
                duringCallback.set(owner.get());
                jdbc.update("INSERT INTO fixture VALUES (1)");
                return true;
            };
            if (transactionCallback) {
                helper.process(KEY, inner -> save.handle());
            } else {
                helper.process(KEY, save);
            }
            afterCallback.set(owner.get());
            assertEquals(1, rowCount());
            if (rollback) {
                status.setRollbackOnly();
            }
        });
        assertAll(
            () -> assertNotNull(duringCallback.get(), "callback runs while holding the lock"),
            () -> assertEquals(duringCallback.get(), afterCallback.get(), "outer transaction still owns the lock"),
            () -> assertNull(owner.get(), "transaction completion releases the owned lock"),
            () -> assertEquals(rollback ? 0 : 1, rowCount()));
    }

    private int rowCount() {
        return jdbc.queryForObject("SELECT COUNT(*) FROM fixture", Integer.class);
    }

    private record InterruptedAttempt(boolean acquired, boolean interrupted) {}
}
