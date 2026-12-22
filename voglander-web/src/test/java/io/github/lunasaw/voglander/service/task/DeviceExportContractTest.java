package io.github.lunasaw.voglander.service.task;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONArray;
import com.alibaba.fastjson2.JSONObject;
import io.github.lunasaw.voglander.client.domain.task.TaskCapabilities;
import io.github.lunasaw.voglander.client.service.task.LongTaskHandler;
import io.github.lunasaw.voglander.common.event.BusinessTaskSseEvent;
import io.github.lunasaw.voglander.manager.domaon.dto.UserDTO;
import io.github.lunasaw.voglander.manager.service.AuthService;
import io.github.lunasaw.voglander.repository.entity.BizTaskDO;
import io.github.lunasaw.voglander.repository.entity.BizTaskExecutionDO;
import io.github.lunasaw.voglander.repository.entity.DeviceDO;
import io.github.lunasaw.voglander.repository.entity.DeviceExportDO;
import io.github.lunasaw.voglander.service.export.DeviceExportAccess;
import io.github.lunasaw.voglander.service.export.DeviceExportHandler;
import io.github.lunasaw.voglander.service.export.DeviceExportProperties;
import io.github.lunasaw.voglander.service.export.DeviceExportService;
import io.github.lunasaw.voglander.web.api.auth.AuthenticatedUserResolver;
import io.github.lunasaw.voglander.web.api.device.DeviceExportController;
import io.github.lunasaw.voglander.web.api.runtime.SharedApifox;
import io.github.lunasaw.voglander.web.api.task.BusinessTaskController;
import io.github.lunasaw.voglander.web.api.task.assembler.BusinessTaskWebAssembler;
import io.github.lunasaw.voglander.web.aspect.ControllerExceptionLogAspect;
import io.github.lunasaw.voglander.web.config.ResourcesConfig;
import io.github.lunasaw.voglander.web.exception.GlobalExceptionHandler;
import io.github.lunasaw.voglander.web.interceptor.JwtAuthInterceptor;
import io.github.lunasaw.voglander.web.interceptor.impl.SameUrlDataInterceptor;
import org.apache.commons.csv.CSVFormat;
import org.apache.commons.csv.CSVParser;
import org.apache.ibatis.builder.xml.XMLMapperBuilder;
import org.apache.ibatis.session.Configuration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.aop.aspectj.annotation.AspectJProxyFactory;
import org.springframework.dao.CannotAcquireLockException;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.mock.web.MockServletContext;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.support.AnnotationConfigWebApplicationContext;
import org.springframework.web.servlet.config.annotation.EnableWebMvc;
import org.springframework.web.servlet.config.annotation.ResourceHandlerRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;
import org.springframework.web.servlet.resource.NoResourceFoundException;

/** Apifox 9185353, 9185440 and 9185441, using the real MVC and task engine with synthetic storage. */
class DeviceExportContractTest {
    private static final String ROOT = "/api/v1/device-exports";
    private static final String TASK = "/api/v1/business-tasks/";
    private static final String EXECUTION = "/api/v1/business-task-executions/";
    private static final String ADMIN = "Bearer admin";
    private static final String MEMBER = "Bearer member";
    private static final String GRANT = "Device:Device:Query";
    private static final String OTHER = "btask_" + "9".repeat(32);

    private final DeviceExportStoreMock store = new DeviceExportStoreMock();
    private final BusinessTaskProperties tasks = new BusinessTaskProperties();
    private final DeviceExportProperties config = new DeviceExportProperties(tasks, "true");
    private final AuthService auth = mock(AuthService.class);
    private final UserDTO admin = actor(1L);
    private final Object exportController;
    private final Object taskController;
    private final MockMvc mvc;
    private final BizTaskDispatcher dispatcher;

    DeviceExportContractTest() {
        when(auth.getUserByToken("admin")).thenReturn(admin);
        when(auth.getUserByToken("member")).thenReturn(actor(2L));
        var accounts = new AuthenticatedUserResolver(auth);
        var access = new DeviceExportAccess(store.users, config);
        var handler = new DeviceExportHandler(config, access, store.exports, store.taskManager,
            store.executionManager, store.clock);
        var image = mock(LongTaskHandler.class);
        when(image.taskType()).thenReturn("IMAGE_COLLECTION");
        when(image.payloadVersion()).thenReturn(1);
        when(image.capabilities()).thenReturn(TaskCapabilities.none());
        var registry = new LongTaskHandlerRegistry(List.of(image, handler));
        var creation = new BizTaskCreateService(registry, store.taskManager, store.clock);
        var service = new DeviceExportService(config, access, creation, store.taskManager, store.exports);
        var center = new BusinessTaskController(store.taskManager, store.executionManager, store.eventManager, registry,
            new BusinessTaskWebAssembler(), creation, accounts, new BusinessTaskAuthorizationService(access));
        taskController = withControllerAdvice(center);
        exportController = withControllerAdvice(new DeviceExportController(accounts, service));
        mvc = MockMvcBuilders.standaloneSetup(taskController, exportController)
            .setControllerAdvice(new GlobalExceptionHandler()).addInterceptors(new JwtAuthInterceptor(auth)).build();
        dispatcher = store.dispatcher(registry);
    }

    private static Object withControllerAdvice(Object controller) {
        var factory = new AspectJProxyFactory(controller);
        factory.setProxyTargetClass(true);
        factory.addAspect(ControllerExceptionLogAspect.class);
        return factory.getProxy();
    }

    @Test
    void submitsReplaysReadsAndDownloadsThroughMvc() throws Exception {
        config.setEnabled(true);
        store.devices.add(device(1, "demo-vog-435", "示例机位"));
        String finished = submit("prepared");
        dispatcher.dispatchRunnableExecutions();
        fixture(OTHER, "IMAGE_COLLECTION", "IMAGE", "COMPLETED");
        JSONArray plan = plan(9185353, 13, 42);
        String created = null;
        for (int i = 1; i <= plan.size(); i++) {
            JSONObject step = plan.getJSONObject(i - 1);
            String who = i <= 2 ? null : i <= 4 ? MEMBER : ADMIN;
            String pathId = switch (i) {
                case 2, 4, 12, 13 -> finished;
                case 8 -> OTHER;
                case 11 -> created;
                default -> null;
            };
            var result = perform(step, who, pathId);
            if (i == 13) {
                var csv = SharedApifox.response("preview:550016273", step.getString("method"), step.getString("path"));
                assertEquals(csv.status(), result.getStatus());
                assertArrayEquals(csv.body().getBytes(StandardCharsets.UTF_8), result.getContentAsByteArray());
                assertCsv(result);
                assertArrayEquals(resource("17919742.csv"), result.getContentAsByteArray());
                continue;
            }
            var data = check(step, result);
            if (i <= 8) {
                assertEquals(2, store.tasks.size());
                assertEquals(1, store.files.size());
            } else if (i <= 10) {
                assertEquals(Set.of("taskId"), data.keySet());
                if (i == 9) created = data.getString("taskId");
                assertTrue(created.matches("btask_[0-9a-f]{32}"));
                assertEquals(created, data.getString("taskId"));
                assertEquals(3, store.tasks.size());
            } else {
                assertEquals("DATA_EXPORT", data.getString("taskType"));
                assertEquals("ONCE", data.getString("taskMode"));
                assertEquals(pathId, data.getString("taskId"));
                assertEquals(i == 11 ? "RUNNING" : "COMPLETED", data.getString("state"));
                assertEquals(i == 11 ? 0 : 1, data.getInteger("successCount"));
                assertEquals(List.of("PROGRESS"), data.getJSONArray("capabilities"));
            }
        }
        dispatcher.dispatchRunnableExecutions();
        var terminal = detail(created);
        assertEquals("COMPLETED", terminal.getString("state"));
        assertEquals(1, terminal.getInteger("successCount"));
        assertEquals(1L, terminal.getLong("progressCurrent"));
        assertEquals(created, submit("scenario-key"));
        assertArrayEquals(resource("17919742.csv"), download(created, ADMIN).getContentAsByteArray());
        var execution = json(get(EXECUTION + terminal.getString("lastExecutionId")).header("Authorization", ADMIN), 200, 0);
        assertEquals("SUCCEEDED", execution.getString("state"));
        assertEquals("SUCCEEDED", execution.getJSONArray("events").getJSONObject(0).getString("eventType"));
        assertFalse(execution.toJSONString().contains("示例机位"));
        assertFalse(execution.toJSONString().contains("NEVER_OUT_435"));
        verifyNoInteractions(store.bus);
    }

    @Test
    void historicalNullAndNamedSubjectsKeepTheirListAndControlContracts() throws Exception {
        var steps = plan(9185440, 15, 45);
        for (int n = 1; n <= 2; n++) {
            String id = "btask_" + Integer.toString(n).repeat(32);
            fixture(id, "DATA_EXPORT", n == 1 ? null : "LEGACY_INVENTORY", "COMPLETED");
        }
        for (boolean enabled : List.of(false, true)) {
            config.setEnabled(enabled);
            for (JSONObject step : steps.toJavaList(JSONObject.class)) {
                var data = check(step, perform(step, ADMIN, null));
                if (step.containsKey("total")) {
                    assertEquals(step.getInteger("total"), data.getInteger("total"));
                    assertEquals(step.getIntValue("total"), data.getJSONArray("items").size());
                }
            }
            var constraints = json(get(TASK + "constraints").header("Authorization", ADMIN), 200, 0);
            assertEquals(List.of("IMAGE_COLLECTION"), constraints.getJSONArray("taskTypes"));
            assertEquals(Set.of("IMAGE_COLLECTION"), constraints.getJSONObject("capabilities").keySet());
            assertEquals(2, json(post(EXECUTION + "getPage").header("Authorization", ADMIN), 200, 0).getInteger("total"));
            for (var task : store.tasks.values()) {
                String execution = task.getLastExecutionId();
                assertEquals("SUCCEEDED", json(get(EXECUTION + execution).header("Authorization", ADMIN), 200, 0)
                    .getString("state"));
                assertEquals("COMPLETED", task.getState());
                assertEquals(0, task.getVersion());
            }
            assertTrue(store.files.isEmpty());
            assertTrue(store.events.isEmpty());
        }
    }

    @Test
    void rejectsClientOverridesConflictsMissingFilesAndStoreFailures() throws Exception {
        var steps = plan(9185441, 11, 33);
        for (JSONObject step : steps.toJavaList(JSONObject.class)) {
            int n = step.getIntValue("number");
            config.setEnabled(n != 11);
            tasks.setEnabled(n != 10);
            store.tasks.clear();
            store.executions.clear();
            store.files.clear();
            doReturn(List.of(GRANT)).when(store.grants).selectActiveGrants(1L, GRANT);
            var pathId = step.getJSONObject("pathValues").getString("taskId");
            if (n == 4) {
                var old = fixture(OTHER, "DATA_EXPORT", "LEGACY_INVENTORY", "COMPLETED");
                old.setIdempotencyKey(step.getJSONObject("headerValues").getString("Idempotency-Key"));
            } else if (pathId != null) {
                fixture(pathId, "DATA_EXPORT", "DEVICE_CSV", n == 5 ? "RUNNING" : "COMPLETED");
                if (n == 6) {
                    var task = store.tasks.get(pathId);
                    var file = new DeviceExportDO();
                    file.setResultId(task.getResultRefId());
                    file.setTaskId(pathId);
                    file.setExecutionId(task.getLastExecutionId());
                    file.setAttempt(1);
                    file.setOwnerId("1");
                    file.setState("READY");
                    file.setExpiresMs(store.clock.millis());
                    store.files.put(file.getResultId(), file);
                }
                if (n == 8) doThrow(new IllegalStateException("NEVER_OUT_435")).when(store.artifacts)
                    .download(any(), eq(pathId), any(), any(), anyLong());
                if (n == 9) doReturn(List.of()).when(store.grants).selectActiveGrants(1L, GRANT);
            }
            int before = store.tasks.size();
            check(step, perform(step, ADMIN, null));
            assertEquals(before, store.tasks.size());
            assertTrue(store.events.isEmpty());
        }
    }

    @Test
    void deniesWeakIdentityOrGrantAndRejectsEverySubmissionWithoutRuntime() throws Exception {
        json(post(ROOT).param("token", "admin").header("Idempotency-Key", "id"), 401, 401);
        json(get(ROOT + "/" + OTHER + "/file").param("token", "admin"), 401, 401);
        json(post(ROOT).header("Authorization", "Bearer expired").header("Idempotency-Key", "id"), 401, 401);
        json(createRequest("id"), 503, 720012);
        check(download(OTHER, ADMIN), 503, 720012);
        config.setEnabled(true);
        for (var key : List.of("", "x".repeat(129), " leading", "中文")) json(createRequest(key), 400, 600001);
        json(createRequest("id").header("Idempotency-Key", "other"), 400, 600001);
        json(createRequest("id").param("ownerId", "1"), 400, 600001);
        admin.setStatus(0);
        json(createRequest("id"), 403, 720006);
        admin.setStatus(1);
        doReturn(false).when(store.accounts).exists(any());
        json(createRequest("id"), 403, 720006);
        doReturn(true).when(store.accounts).exists(any());
        doReturn(List.of("device:device:query", "*", "Task:Control")).when(store.grants).selectActiveGrants(1L, GRANT);
        json(createRequest("id"), 403, 720006);
        check(download(OTHER, ADMIN), 403, 720006);
        doReturn(List.of(GRANT)).when(store.grants).selectActiveGrants(1L, GRANT);
        tasks.setEnabled(false);
        json(createRequest("id"), 503, 720012);
        tasks.setEnabled(true);
        ReflectionTestUtils.setField(config, "runtimeEnabled", false);
        json(createRequest("id"), 503, 720012);
        assertTrue(store.tasks.isEmpty());
        assertTrue(store.executions.isEmpty());
        assertTrue(store.files.isEmpty());
        verifyNoInteractions(store.bus);
    }

    @Test
    void taskCenterHidesOnlyThePrivateSubjectOnRevocationOrReadFailure() throws Exception {
        config.setEnabled(true);
        String id = submit("private");
        String execution = store.executions.keySet().iterator().next();
        fixture(OTHER, "DATA_EXPORT", null, "COMPLETED");
        assertVisibility(ADMIN, 2, 1);
        assertVisibility(MEMBER, 1, 0);
        json(get(TASK + id).header("Authorization", MEMBER), 404, 720000);
        json(get(EXECUTION + execution).header("Authorization", MEMBER), 404, 720001);
        for (String actor : List.of(ADMIN, MEMBER)) {
            int controls = 0;
            for (JSONObject step : plan(9185440, 15, 45).toJavaList(JSONObject.class)) {
                if (!step.getString("path").contains("{taskId}:") || step.getIntValue("number") > 10) continue;
                check(perform(step, actor, id), 404, 720000);
                controls++;
            }
            assertEquals(4, controls);
        }
        assertEquals(2, store.tasks.size());
        assertEquals(0, store.tasks.get(id).getVersion());
        clearInvocations(store.grants);
        config.setEnabled(false);
        assertVisibility(ADMIN, 1, 0);
        verifyNoInteractions(store.grants);
        config.setEnabled(true);
        doThrow(new IllegalStateException("NEVER_OUT_435")).when(store.grants).selectActiveGrants(1L, GRANT);
        assertVisibility(ADMIN, 1, 0);
        json(get(TASK + id).header("Authorization", ADMIN), 404, 720000);
        json(createRequest("another"), 503, 720012);
        check(download(id, ADMIN), 503, 720012);
        doReturn(List.of()).when(store.grants).selectActiveGrants(1L, GRANT);
        assertVisibility(ADMIN, 1, 0);
        check(download(id, ADMIN), 403, 720006);
        dispatcher.dispatchRunnableExecutions();
        verify(store.artifacts, never()).upperBound();
        doReturn(List.of(GRANT)).when(store.grants).selectActiveGrants(1L, GRANT);
        assertFailed(id, "EXPORT_PERMISSION_DENIED");
        verifyNoInteractions(store.bus);
    }

    @Test
    void preservesHistoricalExecutionHintsButDoesNotPublishDeviceExports() throws Exception {
        var historical = fixture(OTHER, "DATA_EXPORT", null, "RUNNING");
        var execution = store.executions.get(historical.getLastExecutionId());
        execution.setVersion(0);
        execution.setAttemptCount(0);
        store.worker.claim(execution.getExecutionId());
        assertEquals("RUNNING", json(get(EXECUTION + execution.getExecutionId()).header("Authorization", ADMIN),
            200, 0).getString("state"));
        verify(store.bus).publishEvent(argThat((BusinessTaskSseEvent event) ->
            OTHER.equals(event.getTaskId()) && "DATA_EXPORT".equals(event.getTaskType())));
        clearInvocations(store.bus);
        config.setEnabled(true);
        String id = submit("private");
        dispatcher.dispatchRunnableExecutions();
        assertCsv(download(id, ADMIN));
        verifyNoInteractions(store.bus);
    }

    @Test
    void twoSimultaneousRequestsUseOneDatabaseWinner() throws Exception {
        config.setEnabled(true);
        store.startConcurrentCreates();
        var threads = Executors.newFixedThreadPool(2);
        try {
            var first = threads.submit(() -> submit("key"));
            var second = threads.submit(() -> submit("key"));
            String id = first.get(10, TimeUnit.SECONDS);
            assertEquals(id, second.get(10, TimeUnit.SECONDS));
            verify(store.taskWrites, times(2)).insertIfAbsent(any());
            assertEquals(1, store.tasks.size());
            assertEquals(1, store.executions.size());
            dispatcher.dispatchRunnableExecutions();
            assertCsv(download(id, ADMIN));
            assertEquals(1, store.files.size());
            assertEquals(1, store.events.size());
        } finally {
            threads.shutdownNow();
        }
    }

    private void assertVisibility(String actor, int count, int running) throws Exception {
        for (String route : List.of(TASK, EXECUTION)) {
            var data = json(post(route + "getPage").header("Authorization", actor), 200, 0);
            assertEquals(count, data.getInteger("total"));
            assertEquals(count, data.getJSONArray("items").size());
            if (count == 1) assertEquals(OTHER, data.getJSONArray("items").getJSONObject(0).getString("taskId"));
        }
        assertEquals(running, json(get(TASK + "statistics").header("Authorization", actor), 200, 0)
            .getInteger("runningCount"));
    }

    private static MockHttpServletRequestBuilder createRequest(String key) {
        return post(ROOT).header("Authorization", ADMIN).header("Idempotency-Key", key);
    }

    private void assertFailed(String id, String code) throws Exception {
        JSONObject task = detail(id);
        assertEquals("FAILED", task.getString("state"));
        assertEquals(1, task.getInteger("failedCount"));
        var execution = json(get(EXECUTION + task.getString("lastExecutionId")).header("Authorization", ADMIN), 200, 0);
        assertEquals("FAILED", execution.getString("state"));
        assertEquals(code, execution.getString("failureCode"));
        assertEquals("FAILED", execution.getJSONArray("events").getJSONObject(0).getString("eventType"));
        check(download(id, ADMIN), 404, 720000);
        assertTrue(store.files.values().stream().noneMatch(file -> id.equals(file.getTaskId())));
    }

    @Test
    void parsesFiveBatchesAsFourQuotedColumnsAndIgnoresLaterInserts() throws Exception {
        assertDeviceProjection();
        config.setEnabled(true);
        String[] names = {"通道 ①", "南门，西侧", "南门,\"一号\"", "两行\r\n两列", null, "", "=2+5", "  -22",
            "@local", "+7", "\t=9", "\r\n@local", "  +5", "\u3000-1", "普通字符\t分隔", "  正常  "};
        String[] prefixes = {"dev-", "+7-", "-9-", "=7-", "@2-"};
        int count = 2053;
        for (int i = 0; i < count; i++) {
            DeviceDO row = device(i * 2L, prefixes[i % prefixes.length] + (100000 + i), names[i % names.length]);
            row.setType(i % 3 + 1);
            store.devices.add(row);
        }
        doAnswer(call -> {
            store.devices.add(device(count * 2L, "NEW", "NEVER_OUT_435"));
            return (count - 1) * 2L;
        }).when(store.artifacts).upperBound();
        String id = submit("multi");
        dispatcher.dispatchRunnableExecutions();
        verify(store.artifacts, times(5)).readBatch(any(), eq((count - 1) * 2L), eq(500));
        var response = download(id, ADMIN);
        assertCsv(response);
        var csv = response.getContentAsString(StandardCharsets.UTF_8);
        assertTrue(csv.endsWith("\r\n"));
        assertFalse(csv.contains("NEVER_OUT_435"));
        assertFalse(csv.contains("192.0.2."));
        try (var parsed = CSVParser.parse(csv, CSVFormat.RFC4180)) {
            var records = parsed.getRecords();
            assertEquals(count + 1, records.size());
            for (int i = 0; i < count; i++) {
                var record = records.get(i + 1);
                DeviceDO row = store.devices.get(i);
                assertEquals(4, record.size());
                assertEquals((i % 5 == 0 ? "" : "'") + row.getDeviceId(), record.get(0));
                assertEquals(switch (i % names.length) {
                    case 4 -> "";
                    case 6, 7, 8, 9, 10, 11, 12, 13 -> "'" + row.getName();
                    default -> row.getName();
                }, record.get(1));
                assertEquals(row.getType().toString(), record.get(2));
                assertEquals("0", record.get(3));
            }
        }
        assertEquals(count, detail(id).getInteger("progressCurrent"));
        assertFalse(detail(id).toJSONString().contains("南门"));
        verifyNoInteractions(store.bus);
    }

    @Test
    void enforcesIndependentByteAndRowLimitsWithoutTruncation() throws Exception {
        config.setEnabled(true);
        String empty = submit("empty");
        dispatcher.dispatchRunnableExecutions();
        assertEquals("deviceId,name,type,status\r\n", download(empty, ADMIN).getContentAsString(StandardCharsets.UTF_8));
        store.devices.add(device(1, "demo-vog-435", "示例机位"));
        int size = resource("17919742.csv").length;
        config.setMaxRows(1);
        config.setMaxBytes(size);
        String exact = submit("exact");
        dispatcher.dispatchRunnableExecutions();
        assertArrayEquals(resource("17919742.csv"), download(exact, ADMIN).getContentAsByteArray());
        config.setMaxBytes(size - 1);
        String bytes = submit("over-bytes");
        dispatcher.dispatchRunnableExecutions();
        assertFailed(bytes, "EXPORT_LIMIT_EXCEEDED");
        config.setMaxBytes(1024);
        store.devices.add(device(2, "sensor", "name"));
        String rows = submit("over-rows");
        dispatcher.dispatchRunnableExecutions();
        assertFailed(rows, "EXPORT_LIMIT_EXCEEDED");
        store.devices.clear();
        store.devices.add(device(3, "sensor", "disallowed\0control"));
        String control = submit("control");
        dispatcher.dispatchRunnableExecutions();
        assertFailed(control, "EXPORT_FAILED");
        assertEquals(2, store.files.size());
    }

    @Test
    void rejectsChangedReferencesCorruptionAndExactExpiryAndCleansOnlyExpiredRows() throws Exception {
        config.setEnabled(true);
        config.setRetentionHours(1);
        String id = submit("first");
        dispatcher.dispatchRunnableExecutions();
        var task = store.tasks.get(id);
        var file = store.files.get(task.getResultRefId());
        task.setOwnerId("2");
        check(download(id, ADMIN), 404, 720000);
        task.setOwnerId("1");
        file.setAttempt(2);
        check(download(id, ADMIN), 404, 720000);
        file.setAttempt(1);
        file.getContent()[0]++;
        check(download(id, ADMIN), 503, 720012);
        file.getContent()[0]--;
        doReturn(List.of()).when(store.grants).selectActiveGrants(1L, GRANT);
        check(download(id, ADMIN), 403, 720006);
        doReturn(List.of(GRANT)).when(store.grants).selectActiveGrants(1L, GRANT);
        store.clock.advance(3599);
        assertCsv(download(id, ADMIN));
        String fresh = submit("second");
        dispatcher.dispatchRunnableExecutions();
        task.setResultRefId(store.tasks.get(fresh).getResultRefId());
        check(download(id, ADMIN), 404, 720000);
        task.setResultRefId(file.getResultId());
        store.clock.advance(1);
        check(download(id, ADMIN), 404, 720000);
        assertEquals(1, store.exports.deleteExpired());
        assertEquals(0, store.exports.deleteExpired());
        check(download(id, ADMIN), 404, 720000);
        assertCsv(download(fresh, ADMIN));
        assertEquals(id, submit("first"));
        assertEquals(2, store.tasks.size());
    }

    @Test
    void boundsTransientRetriesAndRejectsLostLeaseOrRevokedGrantDuringProcessing() throws Exception {
        config.setEnabled(true);
        var temporary = new CannotAcquireLockException("NEVER_OUT_435");
        doThrow(temporary).doReturn(null).when(store.artifacts).upperBound();
        String id = submit("retry");
        dispatcher.dispatchRunnableExecutions();
        check(download(id, ADMIN), 409, 720003);
        assertEquals("RUNNING", detail(id).getString("state"));
        assertEquals("RETRY_WAIT", store.executions.values().iterator().next().getState());
        store.clock.advance(3);
        dispatcher.dispatchRunnableExecutions();
        assertCsv(download(id, ADMIN));
        assertEquals(2, store.files.values().iterator().next().getAttempt());
        doThrow(temporary).when(store.artifacts).upperBound();
        String exhausted = submit("exhausted");
        dispatcher.dispatchRunnableExecutions();
        store.clock.advance(3);
        dispatcher.dispatchRunnableExecutions();
        assertFailed(exhausted, "EXPORT_STORE_UNAVAILABLE");
        doAnswer(call -> {
            store.clock.advance(91);
            return null;
        }).when(store.artifacts).upperBound();
        String lost = submit("lost");
        dispatcher.dispatchRunnableExecutions();
        assertFailed(lost, "EXPORT_FAILED");
        doAnswer(call -> {
            doReturn(List.of()).when(store.grants).selectActiveGrants(1L, GRANT);
            return null;
        }).when(store.artifacts).upperBound();
        String revoked = submit("revoked");
        dispatcher.dispatchRunnableExecutions();
        check(download(revoked, ADMIN), 403, 720006);
        doReturn(List.of(GRANT)).when(store.grants).selectActiveGrants(1L, GRANT);
        assertFailed(revoked, "EXPORT_PERMISSION_DENIED");
        verifyNoInteractions(store.bus);
    }

    @Test
    void rollsBackPromotionAndCompensatesOnlyTheFailedGeneration() throws Exception {
        config.setEnabled(true);
        String first = submit("first");
        dispatcher.dispatchRunnableExecutions();
        String second = submit("second");
        doReturn(0).when(store.taskWrites).applyExecutionSuccess(eq(second), anyInt(), any(), any(), anyLong(),
            anyLong(), any(), anyLong(), any(), any(), any(), any(), any(), any());
        dispatcher.dispatchRunnableExecutions();
        assertFailed(second, "EXPORT_COMMIT_FAILED");
        assertEquals(1, store.files.size());
        assertCsv(download(first, ADMIN));
        verify(store.artifacts).discard(any(), eq(second), any(), eq(1), eq("1"));
        verifyNoInteractions(store.bus);
    }

    @Test
    void leasesRetryThenTerminalizeOnlyThePrivateSubjectWithNoOrphanDownload() throws Exception {
        config.setEnabled(true);
        String id = submit("crash");
        var attempt = store.executions.values().iterator().next();
        var recovery = new BizTaskLeaseRecovery(store.executionManager, store.clock, 10, 2, 5);
        var historical = fixture(OTHER, "DATA_EXPORT", "LEGACY_INVENTORY", "RUNNING");
        var old = store.executions.get(historical.getLastExecutionId());
        old.setVersion(0);
        store.worker.claim(old.getExecutionId());
        store.worker.claim(attempt.getExecutionId());
        clearInvocations(store.bus);
        store.clock.advance(91);
        recovery.recoverExpiredLeases();
        assertEquals("FAILED", old.getState());
        assertEquals("RUNNING", historical.getState());
        assertEquals("RETRY_WAIT", attempt.getState());
        check(download(id, ADMIN), 409, 720003);
        clearInvocations(store.bus);
        store.clock.advance(3);
        store.worker.claim(attempt.getExecutionId());
        assertEquals(2, attempt.getAttemptCount());
        var orphan = new DeviceExportDO();
        orphan.setResultId("staged");
        orphan.setTaskId(id);
        orphan.setExecutionId(attempt.getExecutionId());
        orphan.setAttempt(2);
        orphan.setState("STAGED");
        orphan.setExpiresMs(store.clock.millis());
        store.files.put(orphan.getResultId(), orphan);
        assertEquals(0, store.exports.deleteExpired());
        store.clock.advance(91);
        recovery.recoverExpiredLeases();
        recovery.recoverExpiredLeases();
        assertEquals(1, store.exports.deleteExpired());
        assertEquals(0, store.exports.deleteExpired());
        assertFailed(id, "LEASE_EXPIRED");
        assertEquals(1, store.events.size());
        verifyNoInteractions(store.bus);
    }

    /** Exercise the normal resource fallback and product interceptor paths without a server or database. */
    @EnableWebMvc
    static class ResourceFallback implements WebMvcConfigurer {
        @Override
        public void addResourceHandlers(ResourceHandlerRegistry registry) {
            registry.addResourceHandler("/**").addResourceLocations("classpath:/static/");
        }
    }

    @ParameterizedTest
    @MethodSource(
        "io.github.lunasaw.voglander.repository.config.LegacyExportTaskRouteNegativeTest#removedRoutes")
    void legacyRoutesStayRetired(String method, String path) throws Exception {
        try (var context = new AnnotationConfigWebApplicationContext()) {
            context.setServletContext(new MockServletContext());
            context.register(ResourceFallback.class, ResourcesConfig.class);
            context.addBeanFactoryPostProcessor(beans -> {
                beans.registerSingleton("jwt", new JwtAuthInterceptor(auth));
                beans.registerSingleton("repeat", new SameUrlDataInterceptor());
                beans.registerSingleton("exceptions", new GlobalExceptionHandler());
                beans.registerSingleton("exports", exportController);
                beans.registerSingleton("tasks", taskController);
            });
            context.refresh();
            var resources = MockMvcBuilders.webAppContextSetup(context).build();
            for (boolean enabled : List.of(false, true)) {
                config.setEnabled(enabled);
                var request = request(HttpMethod.valueOf(method), path);
                check(resources.perform(request).andReturn().getResponse(), 401, 401);
                var result = resources.perform(request.header("Authorization", ADMIN)).andReturn();
                assertInstanceOf(NoResourceFoundException.class,
                    result.getResolvedException());
                check(result.getResponse(), 404, 404);
            }
            assertTrue(store.tasks.isEmpty());
            verifyNoInteractions(store.artifacts);
        }
    }

    @Test
    void revocationOrCancellationAfterStagingDiscardsOnlyTheCurrentPrivateFile() throws Exception {
        config.setEnabled(true);
        String first = submit("finished");
        dispatcher.dispatchRunnableExecutions();
        String second = submit("in-flight");
        store.afterStaging = () -> doReturn(List.of()).when(store.grants).selectActiveGrants(1L, GRANT);
        dispatcher.dispatchRunnableExecutions();
        check(download(second, ADMIN), 403, 720006);
        doReturn(List.of(GRANT)).when(store.grants).selectActiveGrants(1L, GRANT);
        assertFailed(second, "EXPORT_PERMISSION_DENIED");
        verify(store.artifacts).discard(any(), eq(second), any(), eq(1), eq("1"));
        verify(store.artifacts, never()).promote(any(), eq(second), any(), anyInt(), any(), any(), anyLong());

        String stopped = submit("cancelled");
        store.afterStaging = () -> {
            var row = store.tasks.get(stopped);
            row.setState("CANCELLING");
            row.setVersion(row.getVersion() + 1);
        };
        dispatcher.dispatchRunnableExecutions();
        assertEquals("CANCELLED", detail(stopped).getString("state"));
        check(download(stopped, ADMIN), 404, 720000);
        verify(store.artifacts).discard(any(), eq(stopped), any(), eq(1), eq("1"));
        verify(store.artifacts, never()).promote(any(), eq(stopped), any(), anyInt(), any(), any(), anyLong());
        assertEquals(1, store.files.size());
        assertCsv(download(first, ADMIN));
        verifyNoInteractions(store.bus);
    }

    /** Bind the SQL behind the mock and reject accidental expansion to credentials or configuration. */
    private void assertDeviceProjection() throws IOException {
        String resource = "mapper/DeviceExportMapper.xml";
        var sql = new Configuration();
        try (var input = getClass().getClassLoader().getResourceAsStream(resource)) {
            assertNotNull(input);
            new XMLMapperBuilder(input, sql, resource, sql.getSqlFragments()).parse();
        }
        var statement = sql.getMappedStatement("io.github.lunasaw.voglander.repository.mapper.DeviceExportMapper.readBatch");
        var args = Map.of("after", 1L, "upper", 4104L, "limit", 500);
        assertEquals("SELECT id, device_id AS deviceId, name, type, status FROM tb_device WHERE id <= ?"
            + " AND id > ? ORDER BY id LIMIT ?", statement.getBoundSql(args).getSql().strip().replaceAll("\\s+", " "));
    }

    private static UserDTO actor(long id) {
        UserDTO user = new UserDTO();
        user.setId(id);
        user.setStatus(1);
        user.setPermissions(List.of("Task:Query", "Task:Control", "Image:Collection:Control", GRANT));
        return user;
    }

    private BizTaskDO fixture(String id, String type, String subject, String state) {
        BizTaskDO row = new BizTaskDO();
        row.setTaskId(id);
        row.setTaskType(type);
        row.setTaskName("fixture");
        row.setSubjectType(subject);
        row.setSubjectId("devices");
        row.setOwnerType("USER");
        row.setOwnerId("1");
        row.setTaskMode("ONCE");
        row.setPayloadVersion(1);
        row.setState(state);
        row.setSuccessCount("COMPLETED".equals(state) ? 1 : 0);
        row.setVersion(0);
        row.setResultRefType("DEVICE_CSV");
        row.setResultRefId(id.substring(6));
        row.setLastExecutionId("bexec_" + id.substring(6));
        store.tasks.put(id, row);
        BizTaskExecutionDO attempt = new BizTaskExecutionDO();
        attempt.setTaskId(id);
        attempt.setExecutionId(row.getLastExecutionId());
        attempt.setAttemptCount(1);
        attempt.setMaxAttempts(2);
        attempt.setState("COMPLETED".equals(state) ? "SUCCEEDED" : "PENDING");
        attempt.setResultRefType(row.getResultRefType());
        attempt.setResultRefId(row.getResultRefId());
        store.executions.put(row.getLastExecutionId(), attempt);
        return row;
    }

    private static DeviceDO device(long cursor, String id, String name) {
        DeviceDO row = new DeviceDO();
        row.setId(cursor);
        row.setDeviceId(id);
        row.setName(name);
        row.setType(1);
        row.setStatus(0);
        row.setIp("192.0.2.1");
        row.setExtend("NEVER_OUT_435");
        return row;
    }

    private static byte[] resource(String name) throws IOException {
        if ("17919742.csv".equals(name)) return Base64.getMimeDecoder().decode(resource(name + ".b64"));
        try (var in = DeviceExportContractTest.class.getResourceAsStream("/apifox/435/" + name)) {
            assertNotNull(in, name);
            return in.readAllBytes();
        }
    }

    private static JSONArray plan(int id, int count, int assertions) throws IOException {
        JSONArray steps = JSON.parseArray(resource(id + ".json"));
        assertEquals(count, steps.size());
        assertEquals(assertions, steps.toJavaList(JSONObject.class).stream().mapToInt(x -> x.getIntValue("assertions")).sum());
        return steps;
    }

    private MockHttpServletResponse perform(JSONObject step, String who, String taskId) throws Exception {
        var values = step.getJSONObject("pathValues");
        String path = step.getString("path");
        if (values.containsKey("taskId")) path = path.replace("{taskId}", taskId == null ? values.getString("taskId") : taskId);
        var request = request(HttpMethod.valueOf(step.getString("method").toUpperCase(Locale.ROOT)), path);
        if (who != null) request.header("Authorization", who);
        step.getJSONObject("headerValues").forEach((k, v) -> request.header(k, "{{qaExportKey}}".equals(v) ? "scenario-key" : v));
        if (step.containsKey("body")) request.contentType(MediaType.APPLICATION_JSON).content(step.getString("body"));
        return mvc.perform(request).andReturn().getResponse();
    }

    private JSONObject check(JSONObject step, MockHttpServletResponse response) throws Exception {
        JSONObject data = check(response, step.getIntValue("status"), step.getIntValue("code"));
        for (JSONObject sample : JSON.parseArray(resource("responses.json")).toJavaList(JSONObject.class)) {
            if (!sample.getInteger("endpointId").equals(step.getInteger("bindId"))
                || sample.getIntValue("httpCode") != response.getStatus()) continue;
            var shared = SharedApifox.response(sample.getIntValue("mockId"), step.getString("method"), step.getString("path"));
            assertEquals(response.getStatus(), shared.status());
            assertEquals(sample.getString("raw"), shared.body());
            var expected = JSON.parseObject(shared.body());
            if (expected.getIntValue("code") != step.getIntValue("code")) continue;
            var actual = JSON.parseObject(response.getContentAsByteArray());
            assertEquals(expected.keySet(), actual.keySet());
            assertEquals(expected.getString("msg"), actual.getString("msg"));
        }
        return data;
    }

    private JSONObject check(MockHttpServletResponse response, int status, int code) throws Exception {
        assertEquals(status, response.getStatus(), response.getContentAsString(StandardCharsets.UTF_8));
        assertFalse(response.getContentAsString(StandardCharsets.UTF_8).contains("NEVER_OUT_435"));
        var body = JSON.parseObject(response.getContentAsByteArray());
        assertEquals(code, body.getInteger("code"));
        if (code != 0) {
            assertFalse(body.containsKey("data"));
            assertNull(response.getHeader("Content-Disposition"));
        }
        return body.getJSONObject("data");
    }

    private JSONObject json(MockHttpServletRequestBuilder request, int http, int code) throws Exception {
        return check(mvc.perform(request).andReturn().getResponse(), http, code);
    }

    private String submit(String key) throws Exception {
        return json(post(ROOT).header("Authorization", ADMIN).header("Idempotency-Key", key), 200, 0).getString("taskId");
    }

    private JSONObject detail(String id) throws Exception {
        return json(get(TASK + id).header("Authorization", ADMIN), 200, 0);
    }

    private MockHttpServletResponse download(String taskId, String who) throws Exception {
        return mvc.perform(get(ROOT + "/" + taskId + "/file").header("Authorization", who)).andReturn().getResponse();
    }

    private static void assertCsv(MockHttpServletResponse response) {
        assertEquals(200, response.getStatus());
        assertEquals("text/csv;charset=UTF-8", response.getContentType());
        assertEquals("attachment; filename=\"devices.csv\"", response.getHeader("Content-Disposition"));
        assertEquals("no-store", response.getHeader("Cache-Control"));
        assertTrue(new String(response.getContentAsByteArray(), StandardCharsets.UTF_8).startsWith("deviceId,name,type,status\r\n"));
    }
}
