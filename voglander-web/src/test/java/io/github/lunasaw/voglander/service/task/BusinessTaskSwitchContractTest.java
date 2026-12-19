package io.github.lunasaw.voglander.service.task;

import static org.assertj.core.api.Assertions.assertThat;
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

import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.lunasaw.voglander.common.constant.task.TaskConstant;
import io.github.lunasaw.voglander.common.exception.ServiceException;
import io.github.lunasaw.voglander.intergration.wrapper.iptv.IptvApiProperties;
import io.github.lunasaw.voglander.manager.domaon.dto.UserDTO;
import io.github.lunasaw.voglander.manager.manager.BizTaskCompletionManager;
import io.github.lunasaw.voglander.manager.manager.BizTaskExecutionManager;
import io.github.lunasaw.voglander.manager.manager.BizTaskManager;
import io.github.lunasaw.voglander.manager.manager.MediaSessionManager;
import io.github.lunasaw.voglander.manager.manager.iptv.IptvSyncLogManager;
import io.github.lunasaw.voglander.manager.service.AuthService;
import io.github.lunasaw.voglander.repository.cache.redis.RedisLockUtil;
import io.github.lunasaw.voglander.repository.entity.BizTaskDO;
import io.github.lunasaw.voglander.repository.entity.BizTaskExecutionDO;
import io.github.lunasaw.voglander.repository.image.ImageCollectionRegionDispatchStore;
import io.github.lunasaw.voglander.repository.image.ImageCollectionRegionRuleStore;
import io.github.lunasaw.voglander.service.image.ImageCollectionRegionChildDispatch;
import io.github.lunasaw.voglander.service.image.ImageCollectionRegionExecutionPolicy;
import io.github.lunasaw.voglander.service.image.ImageCollectionRegionRuleScheduler;
import io.github.lunasaw.voglander.service.image.ImageCollectionRegionRuleService;
import io.github.lunasaw.voglander.service.image.ImageCollectionRegionService;
import io.github.lunasaw.voglander.service.iptv.IptvSyncJob;
import io.github.lunasaw.voglander.service.iptv.IptvSyncService;
import io.github.lunasaw.voglander.service.live.LiveSessionGcService;
import io.github.lunasaw.voglander.service.live.MediaPlayService;
import io.github.lunasaw.voglander.service.subscription.DeviceSubscriptionService;
import io.github.lunasaw.voglander.service.subscription.SubscriptionRefreshScheduler;
import io.github.lunasaw.voglander.service.tianyan.TianyanRegionCatalog;
import io.github.lunasaw.voglander.web.api.auth.AuthenticatedUserResolver;
import io.github.lunasaw.voglander.web.api.image.ImageActorResolver;
import io.github.lunasaw.voglander.web.api.image.ImageCollectionRegionRuleController;
import io.github.lunasaw.voglander.web.api.task.BusinessTaskController;
import io.github.lunasaw.voglander.web.api.task.assembler.BusinessTaskWebAssembler;
import io.github.lunasaw.voglander.web.aspect.ControllerExceptionLogAspect;
import io.github.lunasaw.voglander.web.exception.GlobalExceptionHandler;
import io.github.lunasaw.voglander.web.interceptor.JwtAuthInterceptor;
import io.github.lunasaw.zlm.node.service.NodeService;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.MockedStatic;
import org.springframework.aop.aspectj.annotation.AspectJProxyFactory;
import org.springframework.beans.factory.NoSuchBeanDefinitionException;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.PlatformTransactionManager;

class BusinessTaskSwitchContractTest {
    private static final String MASTER = "voglander.task.enabled=";
    private static final String RUNTIME = "voglander.task.runtime-enabled=";
    private static final String REGION = "voglander.image.region-rules.scheduler-enabled=";
    private static final Clock CLOCK = Clock.fixed(Instant.ofEpochMilli(1700000000000L), ZoneId.systemDefault());
    private static final ObjectMapper JSON = new ObjectMapper();

    private MockedStatic<Clock> clock;

    @BeforeEach
    void fixClock() {
        clock = mockStatic(Clock.class, CALLS_REAL_METHODS);
        clock.when(Clock::systemDefaultZone).thenReturn(CLOCK);
    }

    @AfterEach
    void releaseClock() {
        clock.close();
    }

    private static ApplicationContextRunner region() {
        return new ApplicationContextRunner().withUserConfiguration(ImageCollectionRegionExecutionPolicy.class,
            ImageCollectionRegionRuleService.class, ImageCollectionRegionRuleScheduler.class)
            .withInitializer(ctx -> {
                for (Class<?> type : List.of(ImageCollectionRegionDispatchStore.class, ImageCollectionRegionRuleStore.class,
                    ImageCollectionRegionService.class, ImageCollectionRegionChildDispatch.class, TianyanRegionCatalog.class)) {
                    ctx.getBeanFactory().registerSingleton(type.getSimpleName(), mock(type));
                }
            });
    }

    private static ApplicationContextRunner engine() {
        return engine(null);
    }

    private static ApplicationContextRunner engine(DeviceExportStoreMock store) {
        return region().withUserConfiguration(BusinessTaskExecutorConfiguration.class, BusinessTaskRuntimeConfiguration.class,
            BusinessTaskMetrics.class, SubscriptionRefreshScheduler.class, LiveSessionGcService.class, IptvSyncJob.class)
            .withPropertyValues("iptv.api.enable=true").withBean(SimpleMeterRegistry.class, SimpleMeterRegistry::new)
            .withInitializer(ctx -> {
                ctx.getBeanFactory().registerSingleton("handlers", new LongTaskHandlerRegistry(List.of()));
                ctx.getBeanFactory().registerSingleton("tasks", store == null ? mock(BizTaskManager.class) : store.taskManager);
                ctx.getBeanFactory().registerSingleton("executions", store == null
                    ? mock(BizTaskExecutionManager.class) : store.executionManager);
                for (Class<?> type : List.of(BizTaskCompletionManager.class,
                    RedisLockUtil.class, PlatformTransactionManager.class, DeviceSubscriptionService.class, MediaSessionManager.class,
                    StringRedisTemplate.class, MediaPlayService.class, NodeService.class, IptvApiProperties.class,
                    IptvSyncService.class, IptvSyncLogManager.class)) {
                    ctx.getBeanFactory().registerSingleton(type.getSimpleName(), mock(type));
                }
            });
    }

    @ParameterizedTest
    @CsvSource({
        ",,true,false", ",false,true,false", ",true,true,true",
        "true,,true,false", "true,false,true,false", "true,true,true,true",
        "false,,false,false", "false,false,false,false", "false,true,false,false"
    })
    void switchMatrix(Boolean master, Boolean runtime, boolean pool, boolean active) {
        var runner = engine().withPropertyValues(REGION + true);
        if (master != null) runner = runner.withPropertyValues(MASTER + master);
        if (runtime != null) runner = runner.withPropertyValues(RUNTIME + runtime);
        runner.run(context -> {
            assertThat(context).hasNotFailed();
            assertEquals(pool, context.containsBean(TaskConstant.EXECUTOR_BEAN_NAME));
            assertEquals(active, context.getBeanProvider(BusinessTaskRuntime.class).getIfAvailable() != null);
            assertEquals(active, context.getBeanProvider(IptvSyncJob.class).getIfAvailable() != null);
            context.getBeanProvider(BusinessTaskRuntime.class).ifAvailable(BusinessTaskRuntime::tick);
            context.getBeanProvider(IptvSyncJob.class).ifAvailable(IptvSyncJob::recover);
            int calls = active ? 1 : 0;
            var executions = context.getBean(BizTaskExecutionManager.class);
            var tasks = context.getBean(BizTaskManager.class);
            verify(executions, times(calls)).findExpiredLeases(LocalDateTime.now(CLOCK), 100);
            verify(tasks, times(calls)).findCancellingTaskIds();
            verify(tasks, times(calls)).findDueTasks(any(), eq(100));
            verify(executions, times(calls)).findRunnable(any(), eq(100));
            verify(context.getBean(IptvSyncLogManager.class), times(calls)).recover();
            assertEquals(active, context.getBean(ImageCollectionRegionExecutionPolicy.class).enabled());
            context.getBean(ImageCollectionRegionRuleScheduler.class).poll();
            verify(context.getBean(ImageCollectionRegionDispatchStore.class), times(calls)).rulesForEvaluation(4);
            verifyNoInteractions(context.getBean(ImageCollectionRegionChildDispatch.class));
            context.getBean(SubscriptionRefreshScheduler.class).refresh();
            verify(context.getBean(DeviceSubscriptionService.class)).refreshExpiring();
            context.getBean(LiveSessionGcService.class).gc();
            verify(context.getBean(MediaSessionManager.class)).markTimeoutInvitingAsFailed(any());
            verify(context.getBean(StringRedisTemplate.class)).keys("live:pending_close:*");
        });
    }

    @Test
    void regionPollMustStopEvenIfRuleFlagIsStillEnabled() {
        region().withPropertyValues(MASTER + false, RUNTIME + true, REGION + true).run(context -> {
            context.getBean(ImageCollectionRegionRuleScheduler.class).poll();
            var policy = context.getBean(ImageCollectionRegionExecutionPolicy.class);
            assertFalse(policy.enabled());
            assertThrows(ServiceException.class, () -> policy.requireChild("task-451", "rule", "device", "channel"));
            verifyNoInteractions(context.getBean(ImageCollectionRegionDispatchStore.class),
                context.getBean(ImageCollectionRegionChildDispatch.class));
        });
    }

    @Test
    void preserveMissingExecutorFailuresAndNoncanonicalValues() {
        engine().withPropertyValues(MASTER + "on", RUNTIME + true).run(context ->
            assertThat(context.getStartupFailure()).hasRootCauseInstanceOf(NoSuchBeanDefinitionException.class)
                .hasStackTraceContaining(TaskConstant.EXECUTOR_BEAN_NAME));
        engine().withPropertyValues(MASTER + false, RUNTIME + "on", REGION + true).run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(context).doesNotHaveBean(BusinessTaskRuntime.class);
            assertTrue(context.getBean(ImageCollectionRegionExecutionPolicy.class).enabled());
        });
        engine().withPropertyValues(RUNTIME + true).run(context -> {
            assertThat(context).hasSingleBean(BusinessTaskRuntime.class);
            assertFalse(context.getBean(ImageCollectionRegionExecutionPolicy.class).enabled());
        });
        new ApplicationContextRunner().withUserConfiguration(BusinessTaskRuntimeConfiguration.class)
            .withPropertyValues(MASTER + true, RUNTIME + true).run(context ->
                assertThat(context.getStartupFailure()).hasRootCauseInstanceOf(NoSuchBeanDefinitionException.class));
    }

    @Test
    void queryAndCapabilitiesMatchApifoxWhilePollersRemainStopped() throws Exception {
        var raw = TaskSwitchExamples.DISABLED + TaskSwitchExamples.ENABLED + TaskSwitchExamples.FORBIDDEN
            + TaskSwitchExamples.MISSING + TaskSwitchExamples.QUERY + TaskSwitchExamples.UNAUTH;
        assertEquals("83fb3f2102e63646d526de7de073ca17642483a83031aee3dd8ea60637dd8c33",
            HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(raw.getBytes(StandardCharsets.UTF_8))));
        var store = new DeviceExportStoreMock();
        var row = pendingRetry(store);
        var auth = mock(AuthService.class);
        when(auth.getUserByToken("admin")).thenReturn(user(1L));
        when(auth.getUserByToken("reader")).thenReturn(user(2L, "Task:Query"));
        when(auth.getUserByToken("limited")).thenReturn(user(3L));
        var runner = engine(store).withPropertyValues(RUNTIME + true, REGION + true);
        String capabilities = "/api/v1/image-collection-region-rules/capabilities";
        runner.withPropertyValues(MASTER + false).run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(context).doesNotHaveBean(BusinessTaskRuntime.class);
            when(context.getBean(ImageCollectionRegionDispatchStore.class).ownerAuthorized(1L)).thenReturn(true);
            var mvc = mvc(store, auth, context.getBean(ImageCollectionRegionRuleService.class));
            read(mvc, capabilities, "admin", 200, TaskSwitchExamples.DISABLED);
            String route = "/api/v1/business-task-executions/";
            String path = route + row.getExecutionId();
            read(mvc, path, "reader", 200, TaskSwitchExamples.QUERY);
            read(mvc, path, null, 401, TaskSwitchExamples.UNAUTH);
            read(mvc, path, "limited", 403, TaskSwitchExamples.FORBIDDEN);
            read(mvc, route + "absent", "reader", 404, TaskSwitchExamples.MISSING);
            context.getBean(ImageCollectionRegionRuleScheduler.class).poll();
            context.getBean(LiveSessionGcService.class).gc();
            read(mvc, path, "reader", 200, TaskSwitchExamples.QUERY);
            assertEquals(2, row.getVersion());
            assertEquals("RUNNING", store.tasks.get(row.getTaskId()).getState());
        });
        for (var enabled : List.of(runner, runner.withPropertyValues(MASTER + true))) {
            enabled.run(context -> {
                when(context.getBean(ImageCollectionRegionDispatchStore.class).ownerAuthorized(1L)).thenReturn(true);
                var mvc = mvc(store, auth, context.getBean(ImageCollectionRegionRuleService.class));
                read(mvc, capabilities, "admin", 200, TaskSwitchExamples.ENABLED);
                read(mvc, "/api/v1/business-task-executions/" + row.getExecutionId(), "reader", 200, TaskSwitchExamples.QUERY);
            });
        }
    }

    private static BizTaskExecutionDO pendingRetry(DeviceExportStoreMock store) throws Exception {
        var input = JSON.readTree(TaskSwitchExamples.QUERY).get("data");
        var task = new BizTaskDO();
        task.setTaskId(input.get("taskId").asText());
        task.setTaskType("IMAGE_COLLECTION");
        task.setState("RUNNING");
        store.tasks.put(task.getTaskId(), task);
        var row = new BizTaskExecutionDO();
        row.setTaskId(task.getTaskId());
        row.setExecutionId(input.get("executionId").asText());
        row.setScheduleVersion(1);
        row.setState("RETRY_WAIT");
        row.setAttemptCount(1);
        row.setMaxAttempts(2);
        row.setVersion(2);
        row.setProgressCurrent(0L);
        row.setProgressRevision(0L);
        row.setStartedAt(LocalDateTime.now(CLOCK));
        row.setPlannedAt(row.getStartedAt());
        row.setNextAttemptTime(row.getStartedAt().plusSeconds(70));
        row.setFailureCode("LEASE_EXPIRED");
        row.setFailureMessage("Execution lease expired");
        row.setRetryable(true);
        store.executions.put(row.getExecutionId(), row);
        return row;
    }

    private static UserDTO user(long id, String... permissions) {
        var user = new UserDTO();
        user.setId(id);
        user.setStatus(1);
        user.setPermissions(List.of(permissions));
        return user;
    }

    private static MockMvc mvc(DeviceExportStoreMock store, AuthService auth, ImageCollectionRegionRuleService rules) {
        var registry = new LongTaskHandlerRegistry(List.of());
        var controller = new BusinessTaskController(store.taskManager, store.executionManager, store.eventManager, registry,
            new BusinessTaskWebAssembler(), new BizTaskCreateService(registry, store.taskManager, CLOCK),
            new AuthenticatedUserResolver(auth), new BusinessTaskAuthorizationService());
        var factory = new AspectJProxyFactory(controller);
        factory.setProxyTargetClass(true);
        factory.addAspect(ControllerExceptionLogAspect.class);
        Object proxy = factory.getProxy();
        var region = new ImageCollectionRegionRuleController(new ImageActorResolver(auth), rules);
        return MockMvcBuilders.standaloneSetup(proxy, region).setControllerAdvice(new GlobalExceptionHandler())
            .addInterceptors(new JwtAuthInterceptor(auth)).build();
    }

    private static void read(MockMvc mvc, String path, String token, int status, String expected) throws Exception {
        var request = get(path).servletPath(path);
        if (token != null) request.header("Authorization", "Bearer " + token);
        var response = mvc.perform(request).andReturn().getResponse();
        assertEquals(status, response.getStatus());
        assertEquals(JSON.readTree(expected), JSON.readTree(response.getContentAsByteArray()));
    }
}
