package io.github.lunasaw.voglander.web.api.runtime;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.JsonNode;
import io.github.lunasaw.voglander.common.constant.device.DeviceConstant;
import io.github.lunasaw.voglander.intergration.wrapper.image.config.ImageProperties;
import io.github.lunasaw.voglander.manager.domaon.dto.DeviceChannelDTO;
import io.github.lunasaw.voglander.manager.domaon.dto.DeviceDTO;
import io.github.lunasaw.voglander.manager.domaon.dto.image.ImageCollectionConfigDTO;
import io.github.lunasaw.voglander.manager.manager.DeviceChannelManager;
import io.github.lunasaw.voglander.manager.manager.DeviceManager;
import io.github.lunasaw.voglander.service.task.BusinessTaskAuthorizationService;
import io.github.lunasaw.voglander.service.task.CollectionTaskStoreMock;
import io.github.lunasaw.voglander.web.api.auth.AuthenticatedUserResolver;
import io.github.lunasaw.voglander.web.api.image.ImageActorResolver;
import io.github.lunasaw.voglander.web.api.image.ImageCollectionController;
import io.github.lunasaw.voglander.web.api.image.assembler.ImageCollectionWebAssembler;
import java.util.List;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

class CollectionWorkflowContractTest extends WorkflowReplay {
    private static final Pattern INTERNAL = Pattern.compile("\"(storageKey|stagingKey|workerNode|claimToken|leaseUntil"
        + "|payload|idempotencyKey|internalUrl|uploadRef|imageSet|evidenceSha)\"\\s*:", Pattern.CASE_INSENSITIVE);
    private final CollectionTaskStoreMock store = new CollectionTaskStoreMock();
    private final DeviceManager devices = mock(DeviceManager.class);
    private final DeviceChannelManager channels = mock(DeviceChannelManager.class);
    private final List<Object> controllers;
    private final JsonNode camera;

    CollectionWorkflowContractTest() throws Exception {
        super("tasks-287.json", "6854e1b8fae8932c74ed374aff21b9c831ca5471f0fdea3821e41c3c02067c04");
        admin.setPermissions(List.of("Task:Query", "Task:Control", "Image:Collection:Query",
            "Image:Collection:Create", "Image:Collection:Control"));
        var properties = new ImageProperties();
        var guards = new BusinessTaskAuthorizationService();
        controllers = List.of(advised(store.tasks(new AuthenticatedUserResolver(auth), guards)),
            advised(new ImageCollectionController(new ImageActorResolver(auth), store.collection(devices, channels, properties),
                new ImageCollectionWebAssembler(), properties, guards)));
        camera = cases.at("/9148013/3/include");
        long start = store.now() / 1000 * 1000 + 3600000;
        vars.put("bizStamp", Long.toString(store.now()));
        vars.put("schedBegin", Long.toString(start));
        vars.put("schedEnd", Long.toString(start + 1800000));
    }

    @Override
    void before(int scenario, JsonNode step, MockHttpServletRequestBuilder request) {
        step.path("headers").fields().forEachRemaining(h -> request.header(h.getKey(), expand(h.getValue().asText())));
        if (scenario == 9148013 && step.get("step").intValue() == 14) store.reconcile(vars.get("scheduledId"));
    }

    @Override
    void check(int scenario, JsonNode step, JsonNode body) {
        var data = body.path("data");
        int n = step.get("step").intValue();
        if (step.get("code").intValue() != 0) return;
        assertTrue(data.isObject());
        assertFalse(INTERNAL.matcher(body.toString()).find());
        if (step.has("include")) {
            step.get("include").fields().forEachRemaining(field -> assertEquals(field.getValue(),
                data.required(field.getKey()), scenario + "." + n + " " + field.getKey()));
        }
        if (step.has("capabilities")) {
            var capabilities = JSON.convertValue(data.required("capabilities"), List.class);
            for (var cap : step.get("capabilities")) assertTrue(capabilities.contains(cap.asText()));
        }
        if (step.get("path").asText().endsWith("getPage")) {
            assertTrue(data.required("items").isArray());
            assertEquals(data.required("total").intValue(), data.get("items").size());
        }
        if (scenario == 9148013 || scenario == 9148014) assertEquals("操作成功", body.get("msg").asText());
        if (scenario == 9148013) scheduled(step, n, data);
        if (scenario == 9148014) retry(n, data);
    }

    private void scheduled(JsonNode step, int n, JsonNode data) {
        if (n == 16) {
            assertEquals("CANCELLED", data.at("/items/0/state").asText());
            assertEquals(vars.get("scheduledId"), data.at("/items/0/taskId").asText());
            return;
        }
        String id = data.required("taskId").asText();
        assertTrue(id.matches("btask_[a-f0-9]{32}"));
        if (n == 2) vars.put("scheduledId", id);
        assertEquals(vars.get("scheduledId"), id);
        if (step.has("next")) assertEquals(Long.parseLong(vars.get("schedBegin")), data.required("nextPlanTime").longValue());
        if (n >= 4) {
            assertEquals(Long.parseLong(vars.get("schedBegin")), data.required("scheduleStartTime").longValue());
            assertEquals(Long.parseLong(vars.get("schedEnd")), data.required("scheduleEndTime").longValue());
        }
    }

    private void retry(int n, JsonNode data) {
        if (n == 2 || n == 9)
            assertTrue(JSON.convertValue(data.required("capabilities"), List.class).contains("MANUAL_RETRY"));
        if (n == 3 || n == 10) {
            assertTrue(data.required("finishedAt").isNumber());
            assertTrue(data.get("finishedAt").longValue() >= data.required("plannedAt").longValue());
        }
        if (n == 6 || n == 7) {
            String id = data.required("taskId").asText();
            assertTrue(id.matches("btask_[a-f0-9]{32}"));
            if (n == 6) {
                assertEquals("RUNNING", data.required("state").asText());
                vars.put("retryId", id);
            }
            assertEquals(vars.get("retryId"), id);
        }
        if (n == 5 || n == 8) {
            int failed = 0;
            for (var row : data.get("items")) {
                if ("vgl-failed-task".equals(row.required("taskId").asText())) {
                    assertEquals("FAILED", row.required("state").asText());
                    failed++;
                } else {
                    assertEquals(vars.get("retryId"), row.required("taskId").asText());
                    assertEquals(camera.get("deviceId"), row.required("deviceId"));
                    assertEquals(camera.get("channelId"), row.required("channelId"));
                    assertEquals("VGL-Failed", row.required("taskName").asText());
                    assertEquals("ONCE", row.required("taskMode").asText());
                }
            }
            assertEquals(1, failed);
        }
    }

    @Override
    void binary(String id, JsonNode step, MockHttpServletResponse response) {
        fail(id);
    }

    @Test
    void taskQueryAndMissingTaskControls() {
        run(controllers, 9147896, 9147897, 9147911);
        assertEquals(19, calls.size());
        store.assertCounts(0, 0);
    }

    @Test
    void collectionConstraintsAndMissingCamera() {
        run(controllers, 9147904, 9147908, 9147912);
        assertEquals(14, calls.size());
        store.assertCounts(0, 0);
    }

    @Test
    void scheduleReplayVersionConflictRescheduleAndCancellation() {
        var device = new DeviceDTO();
        device.setDeviceId(camera.get("deviceId").asText());
        device.setName(camera.get("deviceName").asText());
        device.setStatus(DeviceConstant.Status.ONLINE);
        var channel = new DeviceChannelDTO();
        channel.setDeviceId(device.getDeviceId());
        channel.setChannelId(camera.get("channelId").asText());
        channel.setName(camera.get("channelName").asText());
        channel.setStatus(DeviceConstant.Status.ONLINE);
        when(devices.getDtoByDeviceId(device.getDeviceId())).thenReturn(device);
        when(channels.getDtoByDeviceId(device.getDeviceId(), channel.getChannelId())).thenReturn(channel);
        run(controllers, 9148013);
        verify(devices).getDtoByDeviceId(device.getDeviceId());
        assertEquals(17, calls.size());
        store.assertCounts(1, 0);
    }

    @Test
    void rejectedExecutionAndIdempotentRetryKeepHistory() {
        var failed = cases.at("/9148014/1/include");
        var config = new ImageCollectionConfigDTO();
        config.setTaskId(failed.get("taskId").asText());
        config.setDeviceId(camera.get("deviceId").asText());
        config.setDeviceNameSnapshot(camera.get("deviceName").asText());
        config.setChannelId(camera.get("channelId").asText());
        config.setChannelNameSnapshot(camera.get("channelName").asText());
        config.setRetentionPolicy(camera.get("retentionPolicy").asText());
        store.seedFailure(config, failed.get("lastExecutionId").asText(), failed.get("taskName").asText(),
            failed.get("lastFailureCode").asText());
        run(controllers, 9148014);
        verifyNoInteractions(devices, channels);
        store.assertCounts(2, 2);
        assertEquals(11, calls.size());
    }
}
