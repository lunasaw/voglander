package io.github.lunasaw.voglander.service.task;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.lunasaw.voglander.manager.domaon.dto.UserDTO;
import io.github.lunasaw.voglander.manager.domaon.dto.task.BizTaskExecutionDTO;
import io.github.lunasaw.voglander.manager.manager.BizTaskExecutionManager;
import io.github.lunasaw.voglander.manager.service.AuthService;
import io.github.lunasaw.voglander.repository.entity.BizTaskDO;
import io.github.lunasaw.voglander.repository.entity.BizTaskExecutionDO;
import io.github.lunasaw.voglander.repository.mapper.BizTaskExecutionMapper;
import io.github.lunasaw.voglander.web.api.auth.AuthenticatedUserResolver;
import io.github.lunasaw.voglander.web.api.task.BusinessTaskController;
import io.github.lunasaw.voglander.web.api.task.assembler.BusinessTaskWebAssembler;
import io.github.lunasaw.voglander.web.aspect.ControllerExceptionLogAspect;
import io.github.lunasaw.voglander.web.exception.GlobalExceptionHandler;
import io.github.lunasaw.voglander.web.interceptor.JwtAuthInterceptor;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.apache.ibatis.builder.xml.XMLMapperBuilder;
import org.apache.ibatis.session.Configuration;
import org.junit.jupiter.api.Test;
import org.springframework.aop.aspectj.annotation.AspectJProxyFactory;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

class BusinessTaskLeaseMetricsTest {
    private static final String SERIES = "voglander.business.lease.recovery";
    private static final String ROUTE = "/api/v1/business-task-executions/{executionId}";
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Clock CLOCK = Clock.fixed(Instant.ofEpochMilli(1700000068000L), ZoneId.systemDefault());
    private static final LocalDateTime NOW = LocalDateTime.now(CLOCK);

    @Test
    void expiredScanIncludesPrivateTypesWithoutChangingTheRunnableProjection() throws Exception {
        var config = new Configuration();
        String path = "mapper/BizTaskExecutionMapper.xml";
        try (var in = getClass().getClassLoader().getResourceAsStream(path)) {
            assertNotNull(in);
            new XMLMapperBuilder(in, config, path, config.getSqlFragments()).parse();
        }
        String ns = BizTaskExecutionMapper.class.getName() + ".";
        var args = Map.of("now", NOW, "limit", 100);
        var scan = config.getMappedStatement(ns + "selectExpiredLeases");
        String sql = scan.getBoundSql(args).getSql();
        assertTrue(sql.contains("LEFT JOIN tb_biz_task t ON t.task_id=e.task_id"));
        assertTrue(sql.contains("t.task_type AS recovery_task_type"));
        assertTrue(scan.getResultMaps().get(0).getMappedProperties().contains("recoveryTaskType"));
        assertFalse(config.getMappedStatement(ns + "selectRunnable").getBoundSql(args).getSql()
            .contains("recovery_task_type"));
    }

    @Test
    void competingExpiredClaimsCountExactlyOnePrivateTerminalRecovery() throws Exception {
        var executions = mock(BizTaskExecutionManager.class);
        var expired = new BizTaskExecutionDTO();
        expired.setTaskId("private-export");
        expired.setExecutionId("lost");
        expired.setClaimToken("stale");
        expired.setVersion(2);
        expired.setState("RUNNING");
        expired.setLeaseUntil(NOW.minusMinutes(1));
        expired.setAttemptCount(2);
        expired.setMaxAttempts(2);
        expired.setRecoveryTaskType("DATA_EXPORT");
        when(executions.findExpiredLeases(NOW, 100)).thenReturn(List.of(expired));
        var barrier = new CyclicBarrier(2);
        var available = new AtomicBoolean(true);
        when(executions.recoverExpiredLease(any())).thenAnswer(i -> {
            BizTaskExecutionDTO command = i.getArgument(0);
            assertEquals("FAILED", command.getState());
            assertEquals(expired.getVersion(), command.getVersion());
            assertEquals(expired.getClaimToken(), command.getClaimToken());
            barrier.await(5, TimeUnit.SECONDS);
            return available.compareAndSet(true, false);
        });
        var registry = new SimpleMeterRegistry();
        var recovery = new BizTaskLeaseRecovery(executions, CLOCK, 100, 2, 30, new BusinessTaskMetrics(registry));
        var workers = Executors.newFixedThreadPool(2);
        try {
            var first = workers.submit(recovery::recoverExpiredLeases);
            var second = workers.submit(recovery::recoverExpiredLeases);
            first.get(10, TimeUnit.SECONDS);
            second.get(10, TimeUnit.SECONDS);
            assertEquals(1, registry.get(SERIES).tags("task_type", "DATA_EXPORT", "result", "FAILED").counter().count());
        } finally {
            workers.shutdownNow();
            registry.close();
        }
    }

    @Test
    void readRecoveredExecutionAndMissingIdentityThroughMvc() throws Exception {
        var bytes = (TaskMetricExamples.MISSING + TaskMetricExamples.RETRY).getBytes(StandardCharsets.UTF_8);
        assertEquals("7cf4fc8f568141597c592e8a3cae4c666abba7caa4184051d1d4fd8be46a81ea",
            HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)));
        var store = new DeviceExportStoreMock();
        var mvc = mvc(store);
        var expected = JSON.readTree(TaskMetricExamples.RETRY).get("data");
        var task = new BizTaskDO();
        task.setTaskId(expected.get("taskId").asText());
        task.setTaskType("IMAGE_COLLECTION");
        task.setState("RUNNING");
        store.tasks.put(task.getTaskId(), task);
        var row = new BizTaskExecutionDO();
        row.setTaskId(task.getTaskId());
        row.setExecutionId(expected.get("executionId").asText());
        row.setScheduleVersion(1);
        row.setState("RUNNING");
        row.setAttemptCount(1);
        row.setMaxAttempts(2);
        row.setVersion(2);
        row.setProgressCurrent(0L);
        row.setProgressRevision(0L);
        row.setClaimToken("not-public");
        row.setStartedAt(NOW.minusSeconds(68));
        row.setPlannedAt(row.getStartedAt());
        row.setLeaseUntil(NOW.minusSeconds(1));
        row.setRecoveryTaskType(task.getTaskType());
        store.executions.put(row.getExecutionId(), row);
        doAnswer(i -> {
            if (!row.getExecutionId().equals(i.getArgument(0)) || !row.getVersion().equals(i.getArgument(1))
                || !"RUNNING".equals(row.getState()) || !row.getClaimToken().equals(i.getArgument(2))
                || !row.getLeaseUntil().isBefore(i.getArgument(3))) return 0;
            row.setState(i.getArgument(4));
            row.setNextAttemptTime(i.getArgument(5));
            row.setFinishedAt(i.getArgument(6));
            row.setFailureCode(i.getArgument(7));
            row.setFailureMessage(i.getArgument(8));
            row.setRetryable("RETRY_WAIT".equals(row.getState()));
            row.setClaimToken(null);
            row.setLeaseUntil(null);
            row.setVersion(row.getVersion() + 1);
            return 1;
        }).when(store.attempts).recoverExpiredLease(any(), anyInt(), any(), any(), any(), any(), any(), any(), any(), any());
        var registry = new SimpleMeterRegistry();
        try {
            var recovery = new BizTaskLeaseRecovery(store.executionManager, CLOCK, 100, 2, 30, new BusinessTaskMetrics(registry));
            recovery.recoverExpiredLeases();
            recovery.recoverExpiredLeases();
            assertNull(row.getClaimToken());
            assertEquals(3, row.getVersion());
            read(mvc, row.getExecutionId(), 200, TaskMetricExamples.RETRY);
            read(mvc, "absent", 404, TaskMetricExamples.MISSING);
            assertEquals(1, registry.get(SERIES).tags("task_type", task.getTaskType(), "result", "RETRY_WAIT")
                .counter().count());
            assertNull(registry.find("voglander.business.retry.count").counter());
        } finally {
            registry.close();
        }
    }

    private static MockMvc mvc(DeviceExportStoreMock store) {
        var auth = mock(AuthService.class);
        var user = new UserDTO();
        user.setId(2L);
        user.setStatus(1);
        user.setPermissions(List.of("Task:Query"));
        when(auth.getUserByToken("reader")).thenReturn(user);
        var registry = new LongTaskHandlerRegistry(List.of());
        var controller = new BusinessTaskController(store.taskManager, store.executionManager, store.eventManager, registry,
            new BusinessTaskWebAssembler(), new BizTaskCreateService(registry, store.taskManager, CLOCK),
            new AuthenticatedUserResolver(auth), new BusinessTaskAuthorizationService());
        var factory = new AspectJProxyFactory(controller);
        factory.setProxyTargetClass(true);
        factory.addAspect(ControllerExceptionLogAspect.class);
        Object proxy = factory.getProxy();
        return MockMvcBuilders.standaloneSetup(proxy).setControllerAdvice(new GlobalExceptionHandler())
            .addInterceptors(new JwtAuthInterceptor(auth)).build();
    }

    private static void read(MockMvc mvc, String id, int status, String expected) throws Exception {
        var response = mvc.perform(get(ROUTE, id).header("Authorization", "Bearer reader")).andReturn().getResponse();
        assertEquals(status, response.getStatus());
        assertEquals(JSON.readTree(expected), JSON.readTree(response.getContentAsByteArray()));
    }
}
