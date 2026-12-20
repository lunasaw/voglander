package io.github.lunasaw.voglander.web.api.device;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.conditions.AbstractWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.lunasaw.voglander.client.domain.event.DeviceEvent;
import io.github.lunasaw.voglander.intergration.wrapper.gb28181.handler.Gb28181ProtocolHandler;
import io.github.lunasaw.voglander.manager.domaon.dto.DeviceDTO;
import io.github.lunasaw.voglander.manager.domaon.dto.UserDTO;
import io.github.lunasaw.voglander.manager.manager.DeviceManager;
import io.github.lunasaw.voglander.manager.manager.GbEventResultManager;
import io.github.lunasaw.voglander.manager.service.AuthService;
import io.github.lunasaw.voglander.manager.service.DeviceChannelService;
import io.github.lunasaw.voglander.manager.service.DeviceConfigService;
import io.github.lunasaw.voglander.manager.service.DeviceService;
import io.github.lunasaw.voglander.repository.device.DeviceRegistrationStore;
import io.github.lunasaw.voglander.repository.entity.DeviceChannelDO;
import io.github.lunasaw.voglander.repository.entity.DeviceConfigDO;
import io.github.lunasaw.voglander.repository.entity.DeviceDO;
import io.github.lunasaw.voglander.web.exception.GlobalExceptionHandler;
import io.github.lunasaw.voglander.web.interceptor.JwtAuthInterceptor;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.mock.web.MockServletContext;
import org.springframework.test.context.support.TestPropertySourceUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.support.AnnotationConfigWebApplicationContext;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.util.ReflectionTestUtils.setField;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

class GbEventResultContractTest {
    private final ObjectMapper mapper = new ObjectMapper();
    private final DeviceManager devices = mock(DeviceManager.class);
    private final AuthService auth = mock(AuthService.class);
    private final DeviceController controller = new DeviceController();
    private final Gb28181ProtocolHandler handler = new Gb28181ProtocolHandler();
    private final DeviceChannelService channels = mock(DeviceChannelService.class);
    private final DeviceService assets = mock(DeviceService.class);
    private final DeviceRegistrationStore registrations = mock(DeviceRegistrationStore.class);
    private final DeviceConfigService configs = mock(DeviceConfigService.class);
    private final Map<String, DeviceConfigDO> table = new HashMap<>();
    private DeviceChannelDO channel;
    private AnnotationConfigWebApplicationContext context;
    private CyclicBarrier firstInsert;
    private MockMvc mvc;
    private JsonNode cases;
    private DeviceDTO device;

    @BeforeEach
    void inputs() throws Exception {
        Path path = Path.of("scripts/backend-regression/steps-477.json");
        if (!Files.exists(path)) path = Path.of("..").resolve(path);
        cases = mapper.readTree(Files.readAllBytes(path));
        device = mapper.treeToValue(cases.required("device"), DeviceDTO.class);
        device.setExtendInfo(DeviceDTO.parseExtendInfo(device.getExtend()));
        when(devices.getDeviceDTOById(device.getId())).thenReturn(device);
        when(devices.getByDeviceId(device.getDeviceId())).thenReturn(device);
        channel = mapper.treeToValue(cases.required("channel"), DeviceChannelDO.class);
        when(channels.list(any(AbstractWrapper.class))).thenAnswer(i -> {
            AbstractWrapper<?, ?, ?> query = i.getArgument(0);
            assertEquals(device.getDeviceId(), values(query, false).get("device_id"));
            assertTrue(query.getSqlSegment().contains("channel_id IN "));
            return query.getParamNameValuePairs().containsValue(channel.getChannelId()) ? List.of(channel) : List.of();
        });
        mockStore();
        String permission = cases.required("grantedPermission").textValue();
        for (String actor : List.of("reader", "member")) {
            var user = new UserDTO();
            user.setStatus(1);
            user.setId(actor.equals("reader") ? 7L : 8L);
            user.setPermissions(actor.equals("reader") ? List.of(permission) : List.of());
            when(auth.getUserByToken(actor)).thenReturn(user);
        }
        when(auth.hasActiveRolePermission(7L, permission)).thenReturn(true);
        setField(controller, "deviceManager", devices);
        setField(handler, "deviceManager", devices);
        mvc = MockMvcBuilders.standaloneSetup(controller)
            .addInterceptors(new JwtAuthInterceptor(auth)).setControllerAdvice(new GlobalExceptionHandler()).build();
    }

    @SuppressWarnings("unchecked")
    private void deliver(JsonNode n) {
        String[] type = n.required("type").textValue().split("[.]");
        handler.handle(new DeviceEvent(n.required("protocol").textValue(), type[0], type[1],
            n.required("deviceId").textValue(), n.required("correlationId").textValue(), n.required("timestampMs").longValue(),
            mapper.convertValue(n.required("payload"), Map.class), n.required("nodeId").textValue()));
    }

    private JsonNode read(String name) throws Exception {
        var test = cases.required("http").required(name);
        var input = test.required("request");
        String path = input.required("path").textValue();
        assertEquals("GET", input.required("method").textValue());
        var request = get(path).with(r -> { r.setServletPath(path); return r; });
        input.required("headers").fields().forEachRemaining(entry ->
            request.header(entry.getKey(), entry.getValue().textValue().replace("{{", "").replace("}}", "")));
        var response = mvc.perform(request).andReturn().getResponse();
        assertEquals(test.required("status").intValue(), response.getStatus());
        assertTrue(response.getContentType().startsWith("application/json"));
        return mapper.readTree(response.getContentAsByteArray());
    }

    private void check(String name) throws Exception {
        JsonNode actual = read(name);
        JsonNode expected = cases.required("http").required(name).required("body").deepCopy();
        assertEquals(expected.at("/data/extend").isTextual(), actual.at("/data/extend").isTextual());
        assertEquals(expected.at("/data/extendInfo/sdCardStatus").isTextual(),
            actual.at("/data/extendInfo/sdCardStatus").isTextual());
        for (JsonNode json : List.of(actual, expected)) {
            if (json.at("/data/extend").isTextual()) {
                ObjectNode data = (ObjectNode) json.required("data");
                data.set("extend", mapper.readTree(data.required("extend").textValue()));
                ObjectNode info = (ObjectNode) data.required("extendInfo");
                if (info.required("sdCardStatus").isTextual()) {
                    info.set("sdCardStatus", mapper.readTree(info.required("sdCardStatus").textValue()));
                }
            }
        }
        assertEquals(expected, actual, name);
    }

    @Test
    void disabledRetainsOldDetail() throws Exception {
        configure(null);
        cases.required("events").forEach(this::deliver);
        check("legacy");
        configure("false");
        cases.required("events").forEach(this::deliver);
        check("legacy");
        verifyNoInteractions(configs, registrations, channels);
        check("anonymous");
        check("missing");
    }

    @Test
    void enabledReadsAllSevenAndChecksAuthorization() throws Exception {
        configure("true");
        check("legacy");
        cases.required("events").forEach(this::deliver);
        check("full");
        assertEquals(7, table.size());
        table.values().forEach(row -> assertFalse(row.getExtend().contains("private-marker")));
        clearInvocations(configs);
        check("member");
        check("anonymous");
        check("missing");
        when(auth.hasActiveRolePermission(anyLong(), anyString())).thenReturn(false);
        check("legacy");
        verifyNoInteractions(configs);
        assertEquals(cases.at("/device/extend").textValue(), device.getExtend());
        assertNull(device.getExtendInfo().getSdCardStatus());
        configure("false");
        check("legacy");
    }

    @Test
    void missingForeignMixedAndUntrustedTargetsDoNotWrite() throws Exception {
        configure("true");
        var negative = cases.required("negative");
        for (String key : List.of("unknownDevice", "otherProtocol", "wrongChannel", "contradiction",
            "badStatus", "badTime", "empty")) deliver(negative.required(key));
        var events = cases.required("events");
        device.setType(3);
        events.forEach(this::deliver);
        device.setType(1);
        when(registrations.hasRegistration(anyList())).thenReturn(true);
        events.forEach(this::deliver);
        verifyNoInteractions(configs);
        when(registrations.hasRegistration(anyList())).thenReturn(false);
        device.setExtend(cases.required("spoof").textValue());
        check("legacy");
        assertEquals(cases.required("spoof").textValue(), device.getExtend());
        assertTrue(table.isEmpty());
    }

    @Test
    void deletedOrReboundChannelCannotInheritItsOldResults() throws Exception {
        configure("true");
        cases.required("events").forEach(this::deliver);
        check("full");
        channel.setId(77L);
        check("device");
        channel.setDeviceId(cases.required("foreign").textValue());
        check("device");
        channel.setDeviceId(device.getDeviceId());
        channel.setId(cases.at("/channel/id").longValue());
        channel.setCreateTime(LocalDateTime.ofInstant(Instant.ofEpochMilli(cases.at("/events/6/timestampMs").longValue()),
            ZoneId.systemDefault()));
        check("device");
        channel.setCreateTime(null);
        var shadow = new DeviceDO();
        shadow.setDeviceId(channel.getChannelId());
        when(assets.list(any(AbstractWrapper.class))).thenReturn(List.of(shadow));
        check("device");
        reset(assets, channels);
        check("device");
    }

    @Test
    void nullEmptyAndHistoricalExtensionsStayReadOnly() throws Exception {
        configure("true");
        String old = device.getExtend();
        device.setExtend(null);
        assertTrue(read("legacy").requiredAt("/data/extend").isNull());
        device.setExtend("");
        assertEquals("", read("legacy").requiredAt("/data/extend").textValue());
        cases.required("events").forEach(this::deliver);
        var expected = mapper.readTree(cases.at("/http/full/body/data/extend").textValue());
        for (String initial : new String[]{null, ""}) {
            device.setExtend(initial);
            var actual = mapper.readTree(read("full").requiredAt("/data/extend").textValue());
            assertEquals(expected.required("gb28181EventResults"), actual.required("gb28181EventResults"));
            assertEquals(initial, device.getExtend());
        }
        device.setExtend(old);
        device.setCreateTime(LocalDateTime.ofInstant(Instant.ofEpochMilli(cases.at("/events/6/timestampMs").longValue() + 1),
            ZoneId.systemDefault()));
        assertEquals(old, read("legacy").requiredAt("/data/extend").textValue());
        device.setCreateTime(null);
        check("full");
    }

    @Test
    void staleConflictingAndDuplicateEventsPreserveLatest() throws Exception {
        configure("true");
        deliver(cases.at("/negative/older"));
        deliver(cases.at("/events/4"));
        check("upgrade");
        deliver(cases.at("/events/4"));
        deliver(cases.at("/negative/sameTime"));
        deliver(cases.at("/negative/older"));
        check("upgrade");
        verify(configs, times(1)).update(any(LambdaUpdateWrapper.class));
        assertEquals(1, table.size());
    }

    @Test
    void concurrentFirstInsertsResolveToNewest() throws Exception {
        configure("true");
        firstInsert = new CyclicBarrier(2);
        var workers = Executors.newFixedThreadPool(2);
        try {
            var a = workers.submit(() -> deliver(cases.at("/negative/older")));
            var b = workers.submit(() -> deliver(cases.at("/events/4")));
            a.get(10, TimeUnit.SECONDS);
            b.get(10, TimeUnit.SECONDS);
            verify(configs, times(2)).save(any(DeviceConfigDO.class));
            check("upgrade");
            assertEquals(1, table.size());
        } finally {
            workers.shutdownNow();
            assertTrue(workers.awaitTermination(5, TimeUnit.SECONDS));
        }
    }

    @Test
    void failedReadWriteAndPermissionAreIsolated() throws Exception {
        configure("true");
        doThrow(new IllegalStateException()).when(configs).save(any(DeviceConfigDO.class));
        deliver(cases.at("/events/4"));
        check("legacy");
        reset(configs);
        mockStore();
        deliver(cases.at("/negative/older"));
        String original = table.values().iterator().next().getExtend();
        doThrow(new IllegalStateException()).when(configs).update(any(LambdaUpdateWrapper.class));
        deliver(cases.at("/events/4"));
        assertEquals(original, table.values().iterator().next().getExtend());
        reset(configs);
        mockStore();
        cases.required("events").forEach(this::deliver);
        check("full");
        doThrow(new IllegalStateException()).when(registrations).hasRegistration(anyList());
        cases.required("events").forEach(this::deliver);
        check("legacy");
        reset(registrations);
        doThrow(new IllegalStateException()).when(configs).list(any(AbstractWrapper.class));
        check("legacy");
        reset(configs);
        mockStore();
        check("full");
        doThrow(new IllegalStateException()).when(auth).hasActiveRolePermission(anyLong(), anyString());
        check("legacy");
    }

    private void configure(String enabled) {
        close();
        context = new AnnotationConfigWebApplicationContext();
        context.setServletContext(new MockServletContext());
        if (enabled != null) TestPropertySourceUtils.addInlinedPropertiesToEnvironment(context,
            "voglander.gb28181.event-results-enabled=" + enabled);
        context.addBeanFactoryPostProcessor(factory -> {
            factory.registerSingleton("auth", auth);
            factory.registerSingleton("devices", devices);
            factory.registerSingleton("channels", channels);
            factory.registerSingleton("assets", assets);
            factory.registerSingleton("configs", configs);
            factory.registerSingleton("registrations", registrations);
        });
        context.register(GbEventResultManager.class, GbEventResultView.class);
        context.refresh();
        var manager = context.getBeanProvider(GbEventResultManager.class).getIfAvailable();
        var view = context.getBeanProvider(GbEventResultView.class).getIfAvailable();
        assertEquals("true".equals(enabled), manager != null);
        assertEquals("true".equals(enabled), view != null);
        setField(controller, "eventResults", view);
        setField(handler, "eventResults", manager);
    }

    @AfterEach
    void close() {
        if (context != null) context.close();
    }

    @SuppressWarnings("unchecked")
    private void mockStore() {
        for (Class<?> type : List.of(DeviceConfigDO.class, DeviceDO.class, DeviceChannelDO.class)) {
            if (TableInfoHelper.getTableInfo(type) == null) {
                TableInfoHelper.initTableInfo(new MapperBuilderAssistant(new MybatisConfiguration(), "mock"), type);
            }
        }
        when(configs.getOne(any(AbstractWrapper.class))).thenAnswer(i -> {
            var where = values(i.getArgument(0), false);
            assertEquals(device.getId(), where.get("device_id"));
            synchronized (table) {
                return table.get(where.get("config_key"));
            }
        });
        when(configs.list(any(AbstractWrapper.class))).thenAnswer(i -> {
            var where = values(i.getArgument(0), false);
            assertEquals(device.getId(), where.get("device_id"));
            assertEquals("gb.event.v1:%", where.get("config_key"));
            return List.copyOf(table.values());
        });
        when(configs.save(any(DeviceConfigDO.class))).thenAnswer(i -> {
            DeviceConfigDO row = i.getArgument(0);
            assertEquals(device.getId(), row.getDeviceId());
            if (firstInsert != null) firstInsert.await(5, TimeUnit.SECONDS);
            synchronized (table) {
                row.setId(1L + table.size());
                if (table.putIfAbsent(row.getConfigKey(), row) != null) throw new DuplicateKeyException("device config");
                return true;
            }
        });
        when(configs.update(any(LambdaUpdateWrapper.class))).thenAnswer(i -> {
            LambdaUpdateWrapper<DeviceConfigDO> update = i.getArgument(0);
            var where = values(update, false);
            var set = values(update, true);
            assertEquals(device.getId(), where.get("device_id"));
            assertTrue(update.getSqlSegment().contains("config_value < "));
            assertEquals(where.get("config_value"), set.get("config_value"));
            synchronized (table) {
                var row = table.get(where.get("config_key"));
                if (row == null || !row.getId().equals(where.get("id"))
                    || row.getConfigValue().compareTo((String) where.get("config_value")) >= 0) return false;
                row.setConfigValue((String) set.get("config_value"));
                row.setExtend((String) set.get("extend"));
                return true;
            }
        });
    }

    private Map<String, Object> values(AbstractWrapper<?, ?, ?> wrapper, boolean set) {
        String sql = set ? ((LambdaUpdateWrapper<?>) wrapper).getSqlSet() : wrapper.getSqlSegment();
        var binds = Pattern.compile("(\\w+) *(?:=|<|LIKE) *#\\{ew[.]paramNameValuePairs[.](\\w+)").matcher(sql);
        var result = new HashMap<String, Object>();
        while (binds.find()) result.put(binds.group(1), wrapper.getParamNameValuePairs().get(binds.group(2)));
        return result;
    }
}
