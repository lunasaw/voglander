package io.github.lunasaw.voglander.web.api.runtime;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.util.ReflectionTestUtils.setField;

import com.fasterxml.jackson.databind.JsonNode;
import io.github.lunasaw.voglander.common.constant.device.DeviceConstant;
import io.github.lunasaw.voglander.manager.domaon.dto.DeviceChannelDTO;
import io.github.lunasaw.voglander.manager.domaon.dto.DeviceDTO;
import io.github.lunasaw.voglander.manager.manager.DeviceChannelManager;
import io.github.lunasaw.voglander.manager.manager.DeviceManager;
import io.github.lunasaw.voglander.manager.manager.ImageCollectionRegionBindingManager;
import io.github.lunasaw.voglander.repository.image.ImageCollectionRegionBindingStore;
import io.github.lunasaw.voglander.repository.image.ImageCollectionRegionBindingStore.Row;
import io.github.lunasaw.voglander.repository.image.ImageCollectionRegionRuleStore;
import io.github.lunasaw.voglander.repository.image.ImageCollectionRegionRuleStore.RuleDO;
import io.github.lunasaw.voglander.service.image.ImageCollectionRegionRuleService;
import io.github.lunasaw.voglander.service.image.ImageCollectionRegionService;
import io.github.lunasaw.voglander.service.tianyan.AdministrativeRegionLookup;
import io.github.lunasaw.voglander.service.tianyan.TianyanRegionCatalog;
import io.github.lunasaw.voglander.web.api.image.ImageActorResolver;
import io.github.lunasaw.voglander.web.api.image.ImageCollectionRegionController;
import io.github.lunasaw.voglander.web.api.image.ImageCollectionRegionRuleController;
import io.github.lunasaw.voglander.web.api.image.ImageCollectionRegionSettingsController;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

class CollectionRegionWorkflowContractTest extends WorkflowReplay {
    private final ImageCollectionRegionBindingStore bindings = mock(ImageCollectionRegionBindingStore.class);
    private final ImageCollectionRegionRuleStore rules = mock(ImageCollectionRegionRuleStore.class);
    private final DeviceManager devices = mock(DeviceManager.class);
    private final DeviceChannelManager channels = mock(DeviceChannelManager.class);
    private final DeviceDTO camera = new DeviceDTO();
    private final DeviceChannelDTO channel = new DeviceChannelDTO();
    private final List<Object> controllers;
    private Row revision = new Row(0, null, null);
    private RuleDO rule;

    CollectionRegionWorkflowContractTest() throws Exception {
        super("regions-287.json", "396336bcb3dc8cb8394933363ced4e969e31c9a2eddfc1e9ea5d6df43b679d4c");
        admin.setPermissions(List.of("Image:Collection:Query", "Image:Collection:Create", "Image:Collection:Control"));
        vars.put("bizStamp", "1700000060000");
        var authz = new ImageActorResolver(auth);
        var catalog = mock(TianyanRegionCatalog.class);
        var region = new TianyanRegionCatalog.AdministrativeRegion("110000", null, "province", "QA", false);
        when(catalog.version()).thenReturn("sample-v1");
        when(catalog.bindingIdentity()).thenReturn("sample-identity");
        when(catalog.administrativeChildren(null)).thenReturn(List.of(region));
        when(catalog.administrativeRegion(region.code())).thenReturn(region);
        when(catalog.administrativeSearch(eq(region.code()), isNull(), anyInt())).thenReturn(List.of(region));
        when(catalog.administrativeLineage(region.code())).thenReturn(List.of(region.code()));
        when(catalog.administrativePath(region.code()))
            .thenReturn(List.of(new TianyanRegionCatalog.RegionLabel(region.code(), region.label())));
        var service = new ImageCollectionRegionService(catalog, devices, channels,
            new ImageCollectionRegionBindingManager(bindings), "", "");
        var directory = new ImageCollectionRegionController(authz, service);
        setField(directory, "regionLookup", new AdministrativeRegionLookup(catalog, "", "", false));
        controllers = List.of(advised(directory), new ImageCollectionRegionSettingsController(auth, service),
            advised(new ImageCollectionRegionRuleController(authz, new ImageCollectionRegionRuleService(rules, catalog))));
        when(bindings.current()).thenAnswer(i -> revision);
        when(bindings.replace(anyLong(), anyString(), anyString())).thenAnswer(i -> {
            if (revision.revision() != i.getArgument(0, Long.class)) return false;
            revision = new Row(revision.revision() + 1, i.getArgument(1), i.getArgument(2));
            return true;
        });
        doAnswer(i -> {
            assertNull(rule);
            rule = i.getArgument(0);
            assertEquals(1, rule.ownerId());
            return null;
        }).when(rules).insert(any());
        when(rules.findByKey(eq(1L), anyString())).thenAnswer(i ->
            rule != null && rule.idempotencyHash().equals(i.getArgument(1)) ? rule : null);
        when(rules.find(eq(1L), anyString())).thenAnswer(i ->
            rule != null && rule.ruleId().equals(i.getArgument(1)) ? rule : null);
        doAnswer(i -> {
            assertEquals(rule.ruleId(), i.getArgument(1, String.class));
            assertTrue(rule.enabled());
            rule = new RuleDO(rule.ruleId(), rule.ownerId(), rule.idempotencyHash(), rule.taskName(), rule.regionCode(),
                rule.regionVersion(), rule.regionPath(), rule.intervalSeconds(), false, rule.revision() + 1,
                rule.createdAtMs(), i.getArgument(2));
            return null;
        }).when(rules).disable(eq(1L), anyString(), anyLong());
    }

    @Override
    void before(int scenario, JsonNode step, MockHttpServletRequestBuilder request) throws Exception {
        step.path("headers").fields().forEachRemaining(h -> request.header(h.getKey(), expand(h.getValue().asText())));
        int n = step.get("step").intValue();
        // Inventory provisioning, status and teardown belong to the device suite.
        if (scenario == 9147971 && n == 6) {
            var sample = JSON.readTree(expand(cases.at("/9147971/8/body").asText())).at("/bindings/0");
            camera.setDeviceId(sample.required("deviceId").asText());
            camera.setType(1);
            camera.setStatus(DeviceConstant.Status.OFFLINE);
            channel.setChannelId(sample.required("channelId").asText());
            channel.setDeviceId(camera.getDeviceId());
            channel.setStatus(DeviceConstant.Status.ONLINE);
            when(devices.getDtoByDeviceId(camera.getDeviceId())).thenReturn(camera);
            when(channels.getDtoByDeviceId(camera.getDeviceId(), channel.getChannelId())).thenReturn(channel);
        }
        if (scenario == 9147971 && n == 15) camera.setStatus(DeviceConstant.Status.ONLINE);
    }

    @Override
    void check(int scenario, JsonNode step, JsonNode body) {
        if (step.get("code").intValue() != 0) return;
        var data = body.required("data");
        assertTrue(data.isObject());
        int n = step.get("step").intValue();
        String path = step.get("path").asText();
        step.path("include").fields().forEachRemaining(field -> assertEquals(field.getValue(), data.required(field.getKey())));
        if (path.endsWith("/regions")) {
            String first = data.at("/items/0/code").asText();
            assertTrue(first.matches("[0-9]{6}"));
            String version = data.required("regionVersion").asText();
            String identity = data.required("catalogIdentity").asText();
            assertFalse(version.isBlank() || identity.isBlank());
            vars.put("region", first);
            vars.put("rVer", version);
            vars.put("mapRegion", first);
            vars.put("mapVersion", version);
            vars.put("mapIdentity", identity);
        } else if (path.contains("/regions/lookup")) {
            assertTrue(data.required("items").isArray());
            if (scenario == 9147970) {
                assertEquals(vars.get("mapRegion"), data.at("/items/0/code").asText());
                assertEquals(vars.get("mapIdentity"), data.required("catalogIdentity").asText());
            }
        } else if (path.contains("/cameras")) {
            assertTrue(data.required("items").isArray());
            assertEquals(scenario == 9147971 && n == 15 ? 1 : 0, data.get("items").size());
            if (!data.get("items").isEmpty()) assertBinding(data.at("/items/0"));
        } else if (path.startsWith("/business-settings/")) {
            assertEquals(revision.revision(), data.required("revision").longValue());
            if (scenario != 9147905) {
                assertEquals(vars.get("mapIdentity"), data.required("catalogIdentity").asText());
                assertEquals(vars.get("mapVersion"), data.required("regionVersion").asText());
            }
            var rows = data.required("bindings");
            assertTrue(rows.isArray());
            assertEquals(revision.revision() == 1 ? 1 : 0, rows.size());
            if (!rows.isEmpty()) assertBinding(rows.get(0));
        } else if (scenario == 9147906) {
            String id = data.required("ruleId").asText();
            if (n == 4) vars.put("bizRule", id);
            assertEquals(vars.get("bizRule"), id);
            assertEquals(n < 8 ? "ENABLED" : "DISABLED", data.required("definitionState").asText());
            assertEquals(3600, data.required("intervalSeconds").intValue());
            assertFalse(data.has("idempotencyHash"));
        }
    }

    private void assertBinding(JsonNode row) {
        assertEquals(camera.getDeviceId(), row.required("deviceId").asText());
        assertEquals(channel.getChannelId(), row.required("channelId").asText());
        assertEquals(vars.get("mapRegion"), row.required("regionCode").asText());
    }

    @Override
    void binary(String id, JsonNode step, MockHttpServletResponse response) {
        fail(id);
    }

    @Test
    void directoryReplayConflictAndDisableRule() {
        run(controllers, 9147905, 9147906);
        assertEquals(19, calls.size());
        verify(rules).insert(any());
        assertFalse(rule.enabled());
    }

    @Test
    void rejectInvalidBindingAndStaleDirectory() {
        run(controllers, 9147970);
        assertEquals(16, calls.size());
        verify(bindings, never()).replace(anyLong(), anyString(), anyString());
    }

    @Test
    void confirmBindingFilterOfflineRejectStaleAndClear() {
        run(controllers, 9147971, 9147988);
        assertEquals(26, calls.size());
        assertEquals(2, revision.revision());
        verify(bindings).replace(eq(1L), anyString(), anyString());
    }
}
