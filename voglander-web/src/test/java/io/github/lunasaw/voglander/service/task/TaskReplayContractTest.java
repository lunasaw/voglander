package io.github.lunasaw.voglander.service.task;

import static io.github.lunasaw.voglander.service.task.LeaseRecoveryStoreMock.CLOCK;
import static io.github.lunasaw.voglander.service.task.TaskReplayExamples.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.lunasaw.voglander.client.domain.task.TaskExecutionResult;
import io.github.lunasaw.voglander.client.domain.task.TaskResultReference;
import io.github.lunasaw.voglander.client.service.task.LongTaskContext;
import io.github.lunasaw.voglander.client.service.task.LongTaskHandler;
import io.github.lunasaw.voglander.common.constant.task.TaskConstant;
import io.github.lunasaw.voglander.common.event.BusinessTaskSseEvent;
import io.github.lunasaw.voglander.common.exception.ServiceException;
import io.github.lunasaw.voglander.common.exception.ServiceExceptionEnum;
import io.github.lunasaw.voglander.manager.domaon.dto.UserDTO;
import io.github.lunasaw.voglander.manager.service.AuthService;
import io.github.lunasaw.voglander.repository.cache.redis.RedisLockUtil;
import io.github.lunasaw.voglander.service.image.ImageCollectionTaskHandler;
import io.github.lunasaw.voglander.web.api.auth.AuthenticatedUserResolver;
import io.github.lunasaw.voglander.web.api.task.BusinessTaskController;
import io.github.lunasaw.voglander.web.api.task.assembler.BusinessTaskWebAssembler;
import io.github.lunasaw.voglander.web.aspect.ControllerExceptionLogAspect;
import io.github.lunasaw.voglander.web.exception.GlobalExceptionHandler;
import io.github.lunasaw.voglander.web.interceptor.JwtAuthInterceptor;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.aop.aspectj.annotation.AspectJProxyFactory;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.support.TransactionOperations;

/** Recreate dispatchers over the same durable rows. Only the domain action, storage, identity and lock are doubles. */
class TaskReplayContractTest {
    private static final Clock FIRST = Clock.offset(CLOCK, Duration.ofMinutes(-1));
    private static final Clock DUE = Clock.offset(CLOCK, Duration.ofSeconds(10));
    private static final String TASK_PATH = "/api/v1/business-tasks/task-461";
    private static final String EXECUTION_PATH = "/api/v1/business-task-executions/exec-461";
    private static final ObjectMapper JSON = new ObjectMapper();

    private final TaskReplayStore data = new TaskReplayStore();
    private final AtomicInteger attempts = new AtomicInteger();
    private final List<Integer> compensated = new ArrayList<>();
    private final LongTaskHandler handler = mock(LongTaskHandler.class);
    private final RedisLockUtil locks = mock(RedisLockUtil.class);
    private final Map<Integer, Pause> pauses = new HashMap<>();
    private LongTaskHandlerRegistry registry;
    private MockMvc mvc;

    @BeforeEach
    void setup() throws Exception {
        assertEquals(SHA256, HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
            .digest(bodies().getBytes(StandardCharsets.UTF_8))));
        when(locks.generateLockValue()).thenReturn("mock-lock");
        when(locks.lock(anyString(), anyString(), anyInt())).thenReturn(true);
        var image = new ImageCollectionTaskHandler();
        when(handler.taskType()).thenReturn(image.taskType());
        when(handler.payloadVersion()).thenReturn(image.payloadVersion());
        when(handler.capabilities()).thenReturn(image.capabilities());
        when(handler.execute(any(), any())).thenAnswer(i -> {
            LongTaskContext context = i.getArgument(0);
            assertEquals(data.task.getTaskId(), context.taskId());
            assertEquals(data.row.getExecutionId(), context.executionId());
            int attempt = context.attempt();
            attempts.incrementAndGet();
            Pause pause = pauses.get(attempt);
            if (pause != null) pause.waitForRelease();
            return new TaskExecutionResult(new TaskResultReference("IMAGE_ASSET", "asset-439-" + attempt),
                null, null, () -> compensated.add(attempt));
        });
        registry = new LongTaskHandlerRegistry(List.of(handler));
        var auth = mock(AuthService.class);
        when(auth.getUserByToken("reader")).thenReturn(actor(1L, List.of("Task:Query")));
        when(auth.getUserByToken("denied")).thenReturn(actor(2L, List.of()));
        var controller = new BusinessTaskController(data.store.taskManager, data.store.executionManager,
            data.store.eventManager, registry, new BusinessTaskWebAssembler(),
            new BizTaskCreateService(registry, data.store.taskManager, CLOCK), new AuthenticatedUserResolver(auth),
            new BusinessTaskAuthorizationService());
        var factory = new AspectJProxyFactory(controller);
        factory.setProxyTargetClass(true);
        factory.addAspect(ControllerExceptionLogAspect.class);
        Object proxy = factory.getProxy();
        mvc = MockMvcBuilders.standaloneSetup(proxy).setControllerAdvice(new GlobalExceptionHandler())
            .addInterceptors(new JwtAuthInterceptor(auth)).build();
    }

    @Test
    void queueRejectionAndBackoffPreserveRunnableWorkAcrossRescan() throws Exception {
        var rejected = new AtomicInteger();
        Executor full = command -> {
            rejected.incrementAndGet();
            throw new RejectedExecutionException();
        };
        dispatch(FIRST, "blocked", full);
        read(EXECUTION_PATH, "reader", 200, PENDING);
        verifyNoInteractions(locks);
        assertEquals(1, rejected.get());
        expireFirstClaim();
        Clock beforeDue = Clock.offset(DUE, Duration.ofMillis(-1));
        dispatch(beforeDue, "early", full);
        // A stale submission must recheck the time window even if the scanner originally found it runnable.
        worker(beforeDue, "stale-dispatch").execute(data.row.getExecutionId());
        verify(data.store.attempts, times(1)).claim(any(), anyInt(), any(), any(), any(), any());
        assertEquals(1, rejected.get());
        dispatch(DUE, "blocked-again", full);
        assertEquals(2, rejected.get());
        assertEquals(0, attempts.get());
        read(EXECUTION_PATH, "reader", 200, RETRY);
        dispatch(DUE, "replacement", Runnable::run);
        dispatch(DUE, "rescan", Runnable::run);
        assertEquals(1, attempts.get());
        assertDelivered();
    }

    @Test
    void simultaneousWorkersReadingOneRetryVersionHaveASingleWinner() throws Exception {
        expireFirstClaim();
        data.beforeClaim = new CyclicBarrier(2);
        var pool = Executors.newFixedThreadPool(2);
        try {
            var first = pool.submit(() -> dispatch(DUE, "left", Runnable::run));
            var second = pool.submit(() -> dispatch(DUE, "right", Runnable::run));
            first.get(10, TimeUnit.SECONDS);
            second.get(10, TimeUnit.SECONDS);
        } finally {
            pool.shutdownNow();
            assertTrue(pool.awaitTermination(5, TimeUnit.SECONDS));
        }
        verify(data.store.attempts, times(2)).claim(eq("exec-461"), eq(4), any(), any(), any(), any());
        assertEquals(1, attempts.get());
        assertTrue(compensated.isEmpty());
        assertDelivered();
    }

    @Test
    void rejectedJournalRollsBackThenCompensatesOnlyTheFirstAttempt() throws Exception {
        data.db.rejectEvent = true;
        var failure = assertThrows(ServiceException.class, () -> dispatch(FIRST, "first", Runnable::run));
        assertEquals(ServiceExceptionEnum.TASK_STATE_CONFLICT.getCode(), failure.getCode());
        assertEquals(List.of(1), compensated);
        assertEquals(1, data.db.transactions.rollbacks);
        assertEquals(0, data.task.getSuccessCount());
        assertNull(data.task.getResultRefId());
        assertTrue(data.store.events.isEmpty());
        read(EXECUTION_PATH, "reader", 200, CLAIMED);
        data.db.rejectEvent = false;
        recover();
        dispatch(DUE, "second", Runnable::run);
        assertEquals(2, attempts.get());
        assertEquals(List.of(1), compensated);
        assertDelivered();
    }

    @Test
    void staleSuccessCannotOverwriteAReclaimedExecution() throws Exception {
        Pause old = pause(1);
        Pause next = pause(2);
        var pool = Executors.newFixedThreadPool(2);
        try {
            var stale = pool.submit(() -> dispatch(FIRST, "old", Runnable::run));
            old.awaitEntry();
            read(EXECUTION_PATH, "reader", 200, CLAIMED);
            recover();
            var replacement = pool.submit(() -> dispatch(DUE, "second", Runnable::run));
            next.awaitEntry();
            read(EXECUTION_PATH, "reader", 200, RUNNING);
            old.release();
            var failure = assertThrows(ExecutionException.class, () -> stale.get(5, TimeUnit.SECONDS));
            var cause = assertInstanceOf(ServiceException.class, failure.getCause());
            assertEquals(ServiceExceptionEnum.TASK_STATE_CONFLICT.getCode(), cause.getCode());
            read(EXECUTION_PATH, "reader", 200, RUNNING);
            assertEquals("second-claim", data.row.getClaimToken());
            assertTrue(data.store.events.isEmpty());
            next.release();
            replacement.get(5, TimeUnit.SECONDS);
        } finally {
            old.release();
            next.release();
            pool.shutdownNow();
            assertTrue(pool.awaitTermination(5, TimeUnit.SECONDS));
        }
        assertEquals(2, attempts.get());
        assertEquals(List.of(1), compensated);
        assertDelivered();
    }

    @Test
    void rejectedReadsDuringReexecutionCannotChangeOrExposeTheClaim() throws Exception {
        expireFirstClaim();
        Pause next = pause(2);
        var pool = Executors.newSingleThreadExecutor();
        try {
            var work = pool.submit(() -> dispatch(DUE, "second", Runnable::run));
            next.awaitEntry();
            read(EXECUTION_PATH, "reader", 200, RUNNING);
            read(TASK_PATH, null, 401, UNAUTH);
            read(TASK_PATH, "denied", 403, FORBIDDEN);
            read(EXECUTION_PATH, "reader", 200, RUNNING);
            assertEquals("second-claim", data.row.getClaimToken());
            assertEquals(0, data.task.getSuccessCount());
            assertTrue(data.store.events.isEmpty());
            next.release();
            work.get(5, TimeUnit.SECONDS);
        } finally {
            next.release();
            pool.shutdownNow();
            assertTrue(pool.awaitTermination(5, TimeUnit.SECONDS));
        }
        assertDelivered();
    }

    private Pause pause(int attempt) {
        Pause point = new Pause();
        pauses.put(attempt, point);
        return point;
    }

    private static final class Pause {
        private final CountDownLatch entered = new CountDownLatch(1);
        private final CountDownLatch resume = new CountDownLatch(1);

        void waitForRelease() throws InterruptedException {
            entered.countDown();
            assertTrue(resume.await(10, TimeUnit.SECONDS));
        }

        void awaitEntry() throws InterruptedException {
            assertTrue(entered.await(5, TimeUnit.SECONDS));
        }

        void release() { resume.countDown(); }
    }

    private void expireFirstClaim() throws Exception {
        // The first process stops after the durable claim, before executing the Handler.
        assertNotNull(worker(FIRST, "first").claim(data.row.getExecutionId()));
        read(EXECUTION_PATH, "reader", 200, CLAIMED);
        recover();
    }

    private void recover() throws Exception {
        new BizTaskLeaseRecovery(data.store.executionManager, CLOCK, 100, 10, 30).recoverExpiredLeases();
        read(EXECUTION_PATH, "reader", 200, RETRY);
        assertNull(data.row.getClaimToken());
        assertEquals(0, data.task.getFailedCount());
        assertTrue(data.store.events.isEmpty());
    }

    private void dispatch(Clock clock, String node, Executor executor) {
        new BizTaskDispatcher(data.store.executionManager, executor, worker(clock, node), clock, 100)
            .dispatchRunnableExecutions();
    }

    private BizTaskWorker worker(Clock clock, String node) {
        // The mapper double serializes only its conditional write. A real Spring interceptor wraps completion.
        return new BizTaskWorker(data.store.executionManager, data.store.taskManager, registry, data.completion, locks,
            TransactionOperations.withoutTransaction(), clock, node, 50, 10, () -> node + "-claim");
    }

    private void assertDelivered() throws Exception {
        read(EXECUTION_PATH, "reader", 200, EXECUTION);
        read(TASK_PATH, "reader", 200, TASK);
        assertNull(data.row.getLeaseUntil());
        assertNull(data.row.getWorkerNode());
        assertNull(data.row.getClaimToken());
        assertEquals(1, data.db.transactions.commits);
        assertEquals(1, data.store.events.size());
        assertEquals("execution-success:exec-461", data.store.events.get(0).getDedupeKey());
        var emitted = ArgumentCaptor.forClass(BusinessTaskSseEvent.class);
        verify(data.store.bus, times(5)).publishEvent(emitted.capture());
        var events = emitted.getAllValues();
        assertEquals(List.of("CLAIMED", "LEASE_EXPIRED", "CLAIMED", "SUCCEEDED", "SUCCEEDED"),
            events.stream().map(BusinessTaskSseEvent::getEventType).toList());
        assertEquals(TaskConstant.SSE_EXECUTION_STATE, events.get(3).getTopic());
        assertEquals(2, events.get(3).getAttemptNo());
        assertEquals(TaskConstant.SSE_TASK_STATE, events.get(4).getTopic());
        assertEquals("COMPLETED", events.get(4).getTaskState());
        verify(data.db.transport, times(5)).publish(any());
    }

    private void read(String path, String token, int status, String body) throws Exception {
        var request = get(path);
        if (token != null) request.header("Authorization", "Bearer " + token);
        var response = mvc.perform(request).andReturn().getResponse();
        assertEquals(status, response.getStatus());
        var actual = JSON.readTree(response.getContentAsByteArray());
        var expected = JSON.readTree(body);
        if (expected.at("/data/events/0").isObject()) {
            var event = (ObjectNode) actual.at("/data/events/0");
            String id = event.path("eventId").asText();
            assertTrue(id.matches("bevt_[0-9a-f]{32}"));
            assertEquals(data.store.events.get(0).getEventId(), id);
            event.put("eventId", expected.at("/data/events/0/eventId").asText());
        }
        assertEquals(expected, actual);
    }

    private UserDTO actor(long id, List<String> permissions) {
        var actor = new UserDTO();
        actor.setId(id);
        actor.setStatus(1);
        actor.setPermissions(permissions);
        return actor;
    }
}
