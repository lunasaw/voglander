package io.github.lunasaw.voglander.service.task;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.util.ReflectionTestUtils.setField;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import io.github.lunasaw.voglander.manager.assembler.BizTaskAssembler;
import io.github.lunasaw.voglander.manager.assembler.BizTaskEventAssembler;
import io.github.lunasaw.voglander.manager.assembler.BizTaskExecutionAssembler;
import io.github.lunasaw.voglander.manager.manager.BizTaskCompletionManager;
import io.github.lunasaw.voglander.manager.manager.BizTaskEventManager;
import io.github.lunasaw.voglander.manager.manager.BizTaskExecutionManager;
import io.github.lunasaw.voglander.manager.manager.BizTaskManager;
import io.github.lunasaw.voglander.manager.manager.BusinessTaskSseEventPublisher;
import io.github.lunasaw.voglander.manager.manager.DeviceExportManager;
import io.github.lunasaw.voglander.manager.manager.UserManager;
import io.github.lunasaw.voglander.manager.service.BizTaskExecutionService;
import io.github.lunasaw.voglander.manager.service.BizTaskService;
import io.github.lunasaw.voglander.repository.cache.redis.RedisLockUtil;
import io.github.lunasaw.voglander.repository.domain.task.BizTaskExecutionQueryCondition;
import io.github.lunasaw.voglander.repository.entity.BizTaskDO;
import io.github.lunasaw.voglander.repository.entity.BizTaskEventDO;
import io.github.lunasaw.voglander.repository.entity.BizTaskExecutionDO;
import io.github.lunasaw.voglander.repository.entity.DeviceDO;
import io.github.lunasaw.voglander.repository.entity.DeviceExportDO;
import io.github.lunasaw.voglander.repository.mapper.BizTaskEventMapper;
import io.github.lunasaw.voglander.repository.mapper.BizTaskExecutionMapper;
import io.github.lunasaw.voglander.repository.mapper.BizTaskMapper;
import io.github.lunasaw.voglander.repository.mapper.DeviceExportMapper;
import io.github.lunasaw.voglander.repository.mapper.UserMapper;
import io.github.lunasaw.voglander.repository.mapper.UserRoleMapper;
import org.aopalliance.intercept.MethodInterceptor;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.mockito.invocation.InvocationOnMock;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.beans.BeanUtils;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.transaction.support.TransactionOperations;

/** Stateful in-process backing for MockMvc. Task creation, claim, progress, completion and scopes run in production code. */
final class DeviceExportStoreMock {
    final Map<String, BizTaskDO> tasks = new ConcurrentHashMap<>();
    final Map<String, BizTaskExecutionDO> executions = new ConcurrentHashMap<>();
    final Map<String, DeviceExportDO> files = new ConcurrentHashMap<>();
    final List<BizTaskEventDO> events = new ArrayList<>();
    final List<DeviceDO> devices = new ArrayList<>();
    final ClockMock clock = new ClockMock();
    BizTaskWorker worker;
    Runnable afterStaging = () -> {};
    private CyclicBarrier concurrentCreates;
    private final CountDownLatch initialExecution = new CountDownLatch(1);
    final UserMapper accounts = mock(UserMapper.class);
    final UserRoleMapper grants = mock(UserRoleMapper.class);
    final DeviceExportMapper artifacts = mock(DeviceExportMapper.class);
    final BizTaskMapper taskWrites = mock(BizTaskMapper.class);
    final BizTaskExecutionMapper attempts = mock(BizTaskExecutionMapper.class);
    final BizTaskEventMapper journal = mock(BizTaskEventMapper.class);
    final ApplicationEventPublisher bus = mock(ApplicationEventPublisher.class);
    final BizTaskManager taskManager = new BizTaskManager();
    final BizTaskExecutionManager executionManager = new BizTaskExecutionManager();
    final BizTaskEventManager eventManager = new BizTaskEventManager();
    final BizTaskCompletionManager completion = new BizTaskCompletionManager();
    final UserManager users = new UserManager();
    final DeviceExportManager exports = new DeviceExportManager(artifacts, clock);
    private final BizTaskService taskRows = mock(BizTaskService.class);
    private final BizTaskExecutionService executionRows = mock(BizTaskExecutionService.class);

    DeviceExportStoreMock() {
        var metadata = new MapperBuilderAssistant(new MybatisConfiguration(), "device-export-mock");
        for (var type : List.of(BizTaskDO.class, BizTaskExecutionDO.class)) {
            if (TableInfoHelper.getTableInfo(type) == null) TableInfoHelper.initTableInfo(metadata, type);
        }
        setField(users, "userMapper", accounts);
        setField(users, "userRoleMapper", grants);
        when(accounts.exists(any())).thenReturn(true);
        when(grants.selectActiveGrants(1L, "Device:Device:Query")).thenReturn(List.of("Device:Device:Query"));
        var publisher = new BusinessTaskSseEventPublisher(bus);
        for (Object manager : List.of(taskManager, executionManager, completion)) {
            setField(manager, "bizTaskService", taskRows);
            setField(manager, "bizTaskMapper", taskWrites);
            setField(manager, "bizTaskExecutionService", executionRows);
            setField(manager, "businessTaskSseEventPublisher", publisher);
        }
        setField(taskManager, "bizTaskAssembler", new BizTaskAssembler());
        setField(taskManager, "bizTaskExecutionAssembler", new BizTaskExecutionAssembler());
        setField(executionManager, "bizTaskExecutionAssembler", new BizTaskExecutionAssembler());
        setField(executionManager, "bizTaskExecutionMapper", attempts);
        setField(executionManager, "completionManager", transactions());
        setField(eventManager, "bizTaskEventAssembler", new BizTaskEventAssembler());
        setField(eventManager, "bizTaskEventMapper", journal);
        setField(eventManager, "bizTaskManager", taskManager);
        setField(completion, "bizTaskExecutionMapper", attempts);
        setField(completion, "bizTaskEventManager", eventManager);
        setField(completion, "bizTaskAssembler", new BizTaskAssembler());
        taskStorage();
        executionStorage();
        resultStorage();
    }

    BizTaskDispatcher dispatcher(LongTaskHandlerRegistry registry) {
        RedisLockUtil locks = mock(RedisLockUtil.class);
        when(locks.generateLockValue()).thenReturn("mock-lock");
        when(locks.lock(anyString(), anyString(), anyInt())).thenReturn(true);
        worker = new BizTaskWorker(executionManager, taskManager, registry, transactions(), locks,
            TransactionOperations.withoutTransaction(), clock, "mock-worker", 90, 10, () -> UUID.randomUUID().toString());
        return new BizTaskDispatcher(executionManager, Runnable::run, worker, clock, 100);
    }

    /** Model commit/rollback of the storage behind the actual completion manager. */
    private BizTaskCompletionManager transactions() {
        var proxy = new ProxyFactory(completion);
        proxy.addAdvice((MethodInterceptor) call -> {
            var snapshots = new IdentityHashMap<Object, Object>();
            for (var rows : List.of(files.values(), tasks.values(), executions.values())) {
                for (Object row : rows) {
                    var copy = BeanUtils.instantiateClass(row.getClass());
                    BeanUtils.copyProperties(row, copy);
                    snapshots.put(row, copy);
                }
            }
            int before = events.size();
            try {
                return call.proceed();
            } catch (RuntimeException failure) {
                snapshots.forEach((row, copy) -> BeanUtils.copyProperties(copy, row));
                events.subList(before, events.size()).clear();
                throw failure;
            }
        });
        return (BizTaskCompletionManager) proxy.getProxy();
    }

    void startConcurrentCreates() {
        concurrentCreates = new CyclicBarrier(2);
    }

    private void taskStorage() {
        when(taskRows.getOne(any())).thenAnswer(i -> {
            var match = matching(i.getArgument(0)).stream().findFirst().orElse(null);
            // Force both preflight reads before either unique insert. The loser sees only a committed execution.
            if (concurrentCreates != null && match == null && tasks.isEmpty()) {
                concurrentCreates.await(5, TimeUnit.SECONDS);
            }
            return match;
        });
        when(taskRows.page(any(), any())).thenAnswer(i -> page(i.getArgument(0), matching(i.getArgument(1))));
        when(taskRows.count(any())).thenAnswer(i -> (long)matching(i.getArgument(0)).size());
        when(taskWrites.insertIfAbsent(any())).thenAnswer(i -> {
            BizTaskDO row = i.getArgument(0);
            synchronized (tasks) {
                if (tasks.values().stream().anyMatch(t -> Objects.equals(t.getOwnerId(), row.getOwnerId())
                    && Objects.equals(t.getTaskType(), row.getTaskType())
                    && Objects.equals(t.getIdempotencyKey(), row.getIdempotencyKey()))) return 0;
                tasks.put(row.getTaskId(), row);
                return 1;
            }
        });
        when(taskWrites.mirrorExecutionProgress(any(), anyLong(), anyLong(), any(), anyLong(), any()))
            .thenAnswer(i -> {
                BizTaskDO task = tasks.get(i.getArgument(0));
                task.setProgressCurrent(i.getArgument(1));
                task.setProgressTotal(i.getArgument(2));
                task.setProgressMessage(i.getArgument(3));
                task.setProgressRevision(i.getArgument(4));
                return 1;
            });
        when(taskWrites.applyExecutionSuccess(any(), anyInt(), any(), any(), anyLong(), anyLong(), any(), anyLong(),
            any(), any(), any(), any(), any(), any())).thenAnswer(i -> aggregate(i, true));
        when(taskWrites.applyExecutionFailure(any(), anyInt(), any(), any(), anyLong(), anyLong(), any(), anyLong(),
            any(), any(), any(), any(), any())).thenAnswer(i -> aggregate(i, false));
        when(journal.insertIfAbsent(any())).thenAnswer(i -> events.add(i.getArgument(0)) ? 1 : 0);
        when(journal.selectTimeline(any(), any(), anyInt())).thenAnswer(i -> events.stream()
            .filter(e -> e.getExecutionId().equals(i.getArgument(1))).toList());
    }

    private int aggregate(InvocationOnMock i, boolean success) {
        BizTaskDO task = tasks.get(i.getArgument(0));
        if (!task.getVersion().equals(i.getArgument(1))) return 0;
        task.setLastExecutionId(i.getArgument(2));
        task.setProgressCurrent(i.getArgument(4));
        task.setProgressTotal(i.getArgument(5));
        task.setProgressRevision(i.getArgument(7));
        task.setState(i.getArgument(success ? 11 : 8));
        task.setCompletedTime(i.getArgument(success ? 12 : 9));
        if (success) {
            task.setResultRefType(i.getArgument(8));
            task.setResultRefId(i.getArgument(9));
            task.setResultSummary(i.getArgument(10));
            task.setSuccessCount(task.getSuccessCount() + 1);
        } else {
            task.setLastFailureCode(i.getArgument(10));
            task.setLastFailureMessage(i.getArgument(11));
            task.setFailedCount(task.getFailedCount() + 1);
        }
        task.setVersion(task.getVersion() + 1);
        return 1;
    }

    private void executionStorage() {
        when(executionRows.save(any())).thenAnswer(i -> {
            BizTaskExecutionDO row = i.getArgument(0);
            boolean inserted = executions.putIfAbsent(row.getExecutionId(), row) == null;
            initialExecution.countDown();
            return inserted;
        });
        when(executionRows.getOne(any())).thenAnswer(i -> {
            LambdaQueryWrapper<?> query = i.getArgument(0);
            String id = parameter(query, "execution_id");
            if (id != null) return executions.get(id);
            if (concurrentCreates != null) assertTrue(initialExecution.await(5, TimeUnit.SECONDS));
            return executions.values().stream().filter(e -> e.getTaskId().equals(parameter(query, "task_id")))
                .findFirst().orElse(null);
        });
        when(attempts.selectByExecutionIdWithScope(any())).thenAnswer(i -> visible(i.getArgument(0)).stream()
            .findFirst().orElse(null));
        when(attempts.selectPageWithScope(any(), any())).thenAnswer(i -> page(i.getArgument(0), visible(i.getArgument(1))));
        when(attempts.selectExpiredLeases(any(), anyInt())).thenAnswer(i -> executions.values().stream()
            .filter(e -> "RUNNING".equals(e.getState()) && e.getLeaseUntil() != null)
            .filter(e -> e.getLeaseUntil().isBefore(i.getArgument(0))).toList());
        when(attempts.recoverExpiredLease(any(), anyInt(), any(), any(), any(), any(), any(), any(), any(), any()))
            .thenAnswer(i -> {
                var row = executions.get(i.getArgument(0));
                if (!"RUNNING".equals(row.getState()) || !row.getVersion().equals(i.getArgument(1))
                    || !row.getClaimToken().equals(i.getArgument(2)) || !row.getLeaseUntil().isBefore(i.getArgument(3))) return 0;
                row.setState(i.getArgument(4));
                row.setNextAttemptTime(i.getArgument(5));
                row.setFinishedAt(i.getArgument(6));
                row.setFailureCode(i.getArgument(7));
                row.setClaimToken(null);
                row.setLeaseUntil(null);
                row.setVersion(row.getVersion() + 1);
                return 1;
            });
        when(attempts.selectRunnable(any(), anyInt())).thenAnswer(i -> executions.values().stream()
            .filter(e -> "PENDING".equals(e.getState()) || "RETRY_WAIT".equals(e.getState()))
            .filter(e -> e.getNextAttemptTime() == null || !e.getNextAttemptTime().isAfter(i.getArgument(0)))
            .toList());
        when(attempts.claim(any(), anyInt(), any(), any(), any(), any())).thenAnswer(i -> {
            BizTaskExecutionDO row = executions.get(i.getArgument(0));
            if (!row.getVersion().equals(i.getArgument(1))) return 0;
            row.setClaimToken(i.getArgument(2));
            row.setLeaseUntil(i.getArgument(5));
            row.setState("RUNNING");
            row.setAttemptCount(row.getAttemptCount() + 1);
            row.setVersion(row.getVersion() + 1);
            return 1;
        });
        when(attempts.heartbeat(any(), any(), any(), any())).thenAnswer(i -> {
            BizTaskExecutionDO row = claimed(i);
            if (row == null) return 0;
            row.setLeaseUntil(i.getArgument(3));
            return 1;
        });
        when(attempts.updateProgress(any(), any(), anyLong(), anyLong(), any(), anyLong(), any(), any())).thenAnswer(i -> {
            BizTaskExecutionDO row = claimed(i);
            if (row == null || !row.getTaskId().equals(i.getArgument(7))) return 0;
            row.setProgressCurrent(i.getArgument(2));
            row.setProgressTotal(i.getArgument(3));
            row.setProgressMessage(i.getArgument(4));
            row.setProgressRevision(i.getArgument(5));
            return 1;
        });
        when(attempts.completeSuccess(any(), any(), any(), anyLong(), anyLong(), any(), anyLong(), any(), any(), any(),
            any())).thenAnswer(i -> {
                BizTaskExecutionDO row = claimed(i);
                if (row == null) return 0;
                row.setState("SUCCEEDED");
                row.setResultRefType(i.getArgument(7));
                row.setResultRefId(i.getArgument(8));
                row.setResultSummary(i.getArgument(9));
                row.setClaimToken(null);
                return 1;
            });
        when(attempts.markRetryWait(any(), any(), any(), any(), any(), any())).thenAnswer(i -> {
            BizTaskExecutionDO row = claimed(i);
            if (row == null) return 0;
            row.setState("RETRY_WAIT");
            row.setNextAttemptTime(i.getArgument(2));
            row.setClaimToken(null);
            return 1;
        });
        when(attempts.markTerminal(any(), any(), any(), any(), any(), any(), any(), any(), any(), anyBoolean(), any()))
            .thenAnswer(i -> {
                BizTaskExecutionDO row = claimed(i);
                if (row == null) return 0;
                row.setState(i.getArgument(2));
                row.setFailureCode(i.getArgument(7));
                row.setClaimToken(null);
                return 1;
            });
    }

    private BizTaskExecutionDO claimed(InvocationOnMock i) {
        BizTaskExecutionDO row = executions.get(i.getArgument(0));
        return "RUNNING".equals(row.getState()) && Objects.equals(i.getArgument(1), row.getClaimToken()) ? row : null;
    }

    private void resultStorage() {
        when(artifacts.upperBound()).thenAnswer(i -> devices.stream().map(DeviceDO::getId).max(Long::compare).orElse(null));
        when(artifacts.readBatch(any(), anyLong(), anyInt())).thenAnswer(i -> {
            Long cursor = i.getArgument(0);
            return devices.stream().filter(d -> cursor == null || d.getId() > cursor)
                .filter(d -> d.getId() <= (long)i.getArgument(1)).limit((int)i.getArgument(2)).toList();
        });
        when(artifacts.insert(any(DeviceExportDO.class))).thenAnswer(i -> {
            DeviceExportDO row = i.getArgument(0);
            if (files.putIfAbsent(row.getResultId(), row) != null) return 0;
            afterStaging.run();
            return 1;
        });
        when(artifacts.promote(any(), any(), any(), anyInt(), any(), any(), anyLong())).thenAnswer(i -> {
            DeviceExportDO row = staged(i);
            if (row == null || row.getExpiresMs() <= clock.millis()) return 0;
            row.setState("READY");
            return 1;
        });
        when(artifacts.discard(any(), any(), any(), anyInt(), any())).thenAnswer(i -> {
            DeviceExportDO row = staged(i);
            return row != null && files.remove(row.getResultId(), row) ? 1 : 0;
        });
        when(artifacts.download(any(), any(), any(), any(), anyLong())).thenAnswer(i -> {
            DeviceExportDO file = files.get(i.getArgument(0));
            BizTaskExecutionDO execution = executions.get(i.getArgument(2));
            return file != null && execution != null && "READY".equals(file.getState())
                && file.getTaskId().equals(i.getArgument(1)) && file.getExecutionId().equals(i.getArgument(2))
                && file.getOwnerId().equals(i.getArgument(3)) && execution.getAttemptCount() == file.getAttempt()
                && "SUCCEEDED".equals(execution.getState()) && file.getResultId().equals(execution.getResultRefId())
                ? file : null;
        });
        when(artifacts.expired(anyLong(), anyInt())).thenAnswer(i -> files.values().stream().filter(this::expired)
            .limit((int)i.getArgument(1)).map(DeviceExportDO::getResultId).toList());
        when(artifacts.deleteExpired(anyLong(), any())).thenAnswer(i -> {
            List<String> ids = i.getArgument(1);
            return (int)ids.stream().filter(id -> expired(files.get(id))).map(files::remove).count();
        });
    }

    private boolean expired(DeviceExportDO file) {
        if (file == null || file.getExpiresMs() > clock.millis()) return false;
        if ("READY".equals(file.getState())) return true;
        BizTaskExecutionDO execution = executions.get(file.getExecutionId());
        return execution == null || (!"RUNNING".equals(execution.getState())
            && !file.getResultId().equals(execution.getResultRefId()));
    }

    private DeviceExportDO staged(InvocationOnMock i) {
        DeviceExportDO row = files.get(i.getArgument(0));
        return row != null && "STAGED".equals(row.getState()) && row.getTaskId().equals(i.getArgument(1))
            && row.getExecutionId().equals(i.getArgument(2)) && row.getAttempt() == (int)i.getArgument(3)
            && row.getOwnerId().equals(i.getArgument(4)) ? row : null;
    }

    private static String parameter(LambdaQueryWrapper<?> query, String column) {
        var expression = Pattern.compile("\\b" + column + " = #\\{ew.paramNameValuePairs\\.(\\w+)").matcher(query.getSqlSegment());
        return expression.find() ? (String)query.getParamNameValuePairs().get(expression.group(1)) : null;
    }

    // Translate just the task predicates exercised by these requests, including the real bound scope.
    private List<BizTaskDO> matching(LambdaQueryWrapper<BizTaskDO> query) {
        String id = parameter(query, "task_id");
        String type = parameter(query, "task_type");
        String key = parameter(query, "idempotency_key");
        String state = parameter(query, "state");
        boolean scoped = query.getSqlSegment().contains("subject_type IS NULL");
        String owner = parameter(query, "owner_id");
        if (scoped) assertTrue(query.getParamNameValuePairs().containsValue("DEVICE_CSV"));
        return tasks.values().stream().filter(t -> id == null || id.equals(t.getTaskId()))
            .filter(t -> type == null || type.equals(t.getTaskType()))
            .filter(t -> key == null || key.equals(t.getIdempotencyKey()))
            .filter(t -> state == null || state.equals(t.getState()))
            .filter(t -> !scoped || readable(t, owner)).toList();
    }

    private List<BizTaskExecutionDO> visible(BizTaskExecutionQueryCondition query) {
        return executions.values().stream()
            .filter(e -> query.getExecutionId() == null || query.getExecutionId().equals(e.getExecutionId()))
            .filter(e -> readable(tasks.get(e.getTaskId()), query.getDeviceExportOwnerId())).toList();
    }

    private boolean readable(BizTaskDO row, String owner) {
        if (!"DATA_EXPORT".equals(row.getTaskType()) || !"DEVICE_CSV".equals(row.getSubjectType())) return true;
        return owner != null && owner.equals(row.getOwnerId()) && "USER".equals(row.getOwnerType())
            && "devices".equals(row.getSubjectId()) && row.getOrganizationId() == null;
    }

    private static <T> Page<T> page(Page<T> page, List<T> rows) {
        page.setRecords(rows);
        page.setTotal(rows.size());
        return page;
    }

    static final class ClockMock extends Clock {
        private Instant now = Instant.parse("2026-12-19T03:00:00Z");
        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { return Clock.fixed(now, zone); }
        @Override public Instant instant() { return now; }
        void advance(long seconds) { now = now.plusSeconds(seconds); }
    }
}
