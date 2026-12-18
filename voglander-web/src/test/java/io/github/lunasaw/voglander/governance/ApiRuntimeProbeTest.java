package io.github.lunasaw.voglander.governance;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.setup.MockMvcBuilders.standaloneSetup;

import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Clock;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import io.github.lunasaw.voglander.web.api.vision.plugin.events.VisionPluginTaskEventAccess;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import javax.sql.DataSource;

import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import io.github.lunasaw.voglander.common.exception.ServiceException;
import io.github.lunasaw.voglander.manager.domaon.dto.DeviceDTO;
import io.github.lunasaw.voglander.manager.domaon.dto.UserDTO;
import io.github.lunasaw.voglander.manager.manager.AlarmManager;
import io.github.lunasaw.voglander.manager.manager.DeviceManager;
import io.github.lunasaw.voglander.manager.manager.MediaNodeManager;
import io.github.lunasaw.voglander.manager.service.AuthService;
import io.github.lunasaw.voglander.service.image.ImageCollectionRegionRuleService;
import io.github.lunasaw.voglander.service.vision.plugin.events.VisionPluginEventCore;
import io.github.lunasaw.voglander.web.api.alarm.controller.AlarmController;
import io.github.lunasaw.voglander.web.api.auth.AuthenticatedUserResolver;
import io.github.lunasaw.voglander.web.api.device.DeviceController;
import io.github.lunasaw.voglander.web.api.image.ImageActorResolver;
import io.github.lunasaw.voglander.web.api.image.ImageCollectionRegionRuleController;
import io.github.lunasaw.voglander.web.api.medianode.MediaNodeController;
import io.github.lunasaw.voglander.web.api.vision.plugin.events.VisionPluginEventReadController;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.ResultActions;

/** Real Spring MVC binding, converters and handler exception mapping, isolated downstream collaborators. */
final class ApiRuntimeProbeTest {
    private final Map<String, Object> evidence = new TreeMap<>();

    private byte[] capture(String name, ResultActions actions, int expected) throws Exception {
        var response = actions.andReturn().getResponse();
        assertEquals(expected, response.getStatus(), name);
        var headers = new TreeMap<String, Object>();
        response.getHeaderNames().forEach(h -> headers.put(h, response.getHeaders(h)));
        byte[] content = response.getContentAsByteArray();
        String digest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(content));
        evidence.put(name, Map.of("http", expected, "headers", headers, "length", content.length, "sha256", digest));
        return content;
    }

    @org.junit.jupiter.api.Test
    void replay() throws Exception {
        Path file = Path.of("target/api-runtime.json");
        Files.deleteIfExists(file);
        var manager = mock(DeviceManager.class);
        var device = new DeviceController();
        ReflectionTestUtils.setField(device, "deviceManager", manager);
        when(manager.pageQuery(eq(2), eq(10), any())).thenReturn(new Page<DeviceDTO>(2, 10));
        var devices = standaloneSetup(device).build();
        String page = "/api/v1/device/pageListByEntity/";
        var payload = capture("V22-empty", devices.perform(get(page + "2/10").param("status", "1")), 200);
        assertTrue(ContractTypes.JSON.readTree(payload).path("data").path("records").isArray());
        verify(manager).pageQuery(eq(2), eq(10), argThat(q -> Integer.valueOf(1).equals(q.getEntity().getStatus())));
        capture("V22-invalid", devices.perform(get(page + "bad/10")), 400);

        var node = new MediaNodeController();
        var nodes = mock(MediaNodeManager.class);
        ReflectionTestUtils.setField(node, "mediaNodeManager", nodes);
        var media = standaloneSetup(node).build();
        capture("V38-missing", media.perform(get("/api/v1/mediaNode/get").param("serverId", "absent")), 200);
        verify(nodes).getMediaNodeDTOByEntity(argThat(n -> "absent".equals(n.getServerId())));

        var auth = mock(AuthService.class);
        var admin = new UserDTO();
        admin.setId(1L);
        admin.setStatus(1);
        var member = new UserDTO();
        member.setId(2L);
        when(auth.getUserByToken("admin")).thenReturn(admin);
        when(auth.getUserByToken("member")).thenReturn(member);
        var rules = mock(ImageCollectionRegionRuleService.class);
        var mvc = standaloneSetup(new ImageCollectionRegionRuleController(new ImageActorResolver(auth), rules)).build();
        String path = "/api/v1/image-collection-region-rules";
        capture("V37-anonymous", mvc.perform(get(path)), 401);
        capture("V37-forbidden", mvc.perform(get(path).header("Authorization", "Bearer member")), 403);
        verifyNoInteractions(rules);
        when(rules.list(1L, null, 50)).thenReturn(new ImageCollectionRegionRuleService.RulePage(List.of(), null));
        capture("V37-default", mvc.perform(get(path).header("Authorization", "Bearer admin")), 200);
        verify(rules).list(1L, null, 50);
        when(rules.detail(1L, "missing")).thenThrow(new ServiceException(404, "missing"));
        capture("V37-missing", mvc.perform(get(path + "/missing").header("Authorization", "Bearer admin")), 404);

        var alarm = new AlarmController();
        var alarms = mock(AlarmManager.class);
        ReflectionTestUtils.setField(alarm, "alarmManager", alarms);
        var ack = standaloneSetup(alarm).build();
        capture("V51-empty-body", ack.perform(post("/api/v1/alarm/ack").contentType("application/json")), 400);
        verifyNoInteractions(alarms);

        Path approved = Path.of("target/approved-ack.bin");
        if (System.getProperty("api.apifox.sha256") != null) {
            byte[] input = Files.readAllBytes(approved);
            String actual = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(input));
            assertEquals(System.getProperty("api.apifox.sha256"), actual);
            var id = ContractTypes.JSON.readTree(input).required("id");
            assertTrue(id.isIntegralNumber() && id.canConvertToLong());
            when(alarms.ack(id.longValue())).thenReturn(true);
            capture("V51-approved", ack.perform(post("/api/v1/alarm/ack").contentType("application/json").content(input)), 200);
            verify(alarms).ack(id.longValue());
        }

        var source = mock(DataSource.class);
        var events = standaloneSetup(new VisionPluginEventReadController(source, new AuthenticatedUserResolver(auth),
            new DefaultListableBeanFactory().getBeanProvider(VisionPluginTaskEventAccess.class))).build();
        String stream = "/api/v1/vision/plugins/tasks/task/events/stream";
        capture("V46-unauthorized", events.perform(get(stream)), 401);
        capture("V46-no-grant", events.perform(get(stream).header("Authorization", "Bearer member")), 403);
        var core = new VisionPluginEventCore(source, Clock.systemUTC());
        var binding = new VisionPluginEventCore.Binding("site", "task", "execution", "detector", 1);
        var rejected = assertThrows(VisionPluginEventCore.Rejected.class, () -> core.append(binding, new byte[0]));
        assertEquals(400, rejected.status());
        evidence.put("V29-empty", List.of(rejected.status(), rejected.code()));
        verifyNoInteractions(source);
        var grants = new DefaultListableBeanFactory();
        VisionPluginTaskEventAccess allowed = (actor, task) ->
            java.util.Optional.of(new VisionPluginTaskEventAccess.AuthorizedTask("site", task));
        grants.registerSingleton("testGrant", allowed);
        var connection = mock(Connection.class);
        var query = mock(PreparedStatement.class);
        var rows = mock(ResultSet.class);
        when(source.getConnection()).thenReturn(connection);
        when(connection.prepareStatement(anyString())).thenReturn(query);
        when(query.executeQuery()).thenReturn(rows);
        when(rows.next()).thenReturn(true, false);
        when(rows.getLong(1)).thenReturn(23L);
        when(rows.getString(2)).thenReturn("event");
        when(rows.getString(3)).thenReturn("execution");
        when(rows.getString(4)).thenReturn("person");
        when(rows.getLong(5)).thenReturn(1790000000000L);
        var granted = standaloneSetup(new VisionPluginEventReadController(source, new AuthenticatedUserResolver(auth),
            grants.getBeanProvider(VisionPluginTaskEventAccess.class))).build();
        var frame = capture("V46-reconnect", granted.perform(get(stream).header("Authorization", "Bearer member")
            .header("Last-Event-ID", "22")), 200);
        assertTrue(new String(frame, java.nio.charset.StandardCharsets.UTF_8).contains("event: vision-detected"));
        verify(query).setLong(4, 22L);
        ContractTypes.JSON.writerWithDefaultPrettyPrinter().writeValue(file.toFile(), evidence);
        Path expected = Path.of("../scripts/governance/api/runtime-digests.json");
        var standard = (com.fasterxml.jackson.databind.node.ObjectNode) ContractTypes.JSON.readTree(file.toFile());
        standard.remove("V51-approved");
        assertEquals(ContractTypes.JSON.readTree(expected.toFile()), standard,
            "API-01 Spring MVC behavior changed. Keep original framing, permissions, status and response bytes.");
    }
}
