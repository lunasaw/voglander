package io.github.lunasaw.voglander.intergration.wrapper.gb28181.cascade;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONObject;
import gov.nist.javax.sip.message.MessageFactoryImpl;
import gov.nist.javax.sip.message.SIPRequest;
import io.github.lunasaw.gb28181.common.entity.notify.DeviceAlarmNotify;
import io.github.lunasaw.gb28181.common.entity.query.DeviceConfigDownload;
import io.github.lunasaw.gb28181.common.entity.query.DeviceQuery;
import io.github.lunasaw.gb28181.common.entity.query.PresetQuery;
import io.github.lunasaw.gb28181.common.entity.response.DeviceConfigDownloadResponse;
import io.github.lunasaw.gb28181.common.entity.response.PresetQueryResponse;
import io.github.lunasaw.gb28181.common.transmit.cmd.CommandContext;
import io.github.lunasaw.gb28181.common.transmit.cmd.CommandStrategy;
import io.github.lunasaw.gb28181.common.transmit.cmd.CommandStrategyFactory;
import io.github.lunasaw.gb28181.common.entity.response.DeviceConfigResponse;
import io.github.lunasaw.gbproxy.client.eventbus.internal.ClientListenerAdapter;
import io.github.lunasaw.gbproxy.client.transmit.cmd.ClientCommandSender;
import io.github.lunasaw.gbproxy.client.transmit.request.message.handler.query.ConfigDownloadMessageHandler;
import io.github.lunasaw.sip.common.service.ClientDeviceSupplier;
import io.github.lunasaw.gbproxy.server.transmit.cmd.DeviceSessionCache;
import io.github.lunasaw.gbproxy.server.transmit.request.message.response.ConfigDownloadResponseMessageHandler;
import io.github.lunasaw.gbproxy.server.transmit.request.message.response.PresetQueryResponseMessageHandler;
import io.github.lunasaw.sip.common.entity.Device;
import io.github.lunasaw.sip.common.entity.FromDevice;
import io.github.lunasaw.sip.common.entity.ToDevice;
import io.github.lunasaw.sip.common.service.ServerDeviceSupplier;
import io.github.lunasaw.sip.common.transmit.event.message.MessageHandler;
import io.github.lunasaw.sip.common.transmit.event.request.SipRequestProcessorAbstract;
import io.github.lunasaw.voglander.common.constant.cascade.CascadeConstant.SubType;
import io.github.lunasaw.voglander.common.enums.DeviceAgreementEnum;
import io.github.lunasaw.voglander.common.event.AlarmCreatedEvent;
import io.github.lunasaw.voglander.intergration.wrapper.gb28181.server.command.ChannelArchiveCommand;
import io.github.lunasaw.voglander.manager.domaon.dto.DeviceChannelDTO;
import io.github.lunasaw.voglander.manager.domaon.dto.DeviceDTO;
import io.github.lunasaw.voglander.manager.domaon.dto.cascade.CascadeChannelDTO;
import io.github.lunasaw.voglander.manager.domaon.dto.cascade.CascadePlatformDTO;
import io.github.lunasaw.voglander.manager.domaon.dto.cascade.CascadeSubscribeDTO;
import io.github.lunasaw.voglander.manager.manager.CascadeChannelManager;
import io.github.lunasaw.voglander.manager.manager.CascadePlatformManager;
import io.github.lunasaw.voglander.manager.manager.CascadeRecordRequestManager;
import io.github.lunasaw.voglander.manager.manager.CascadeSubscribeManager;
import io.github.lunasaw.voglander.manager.manager.DeviceChannelManager;
import io.github.lunasaw.voglander.manager.manager.DeviceManager;
import java.net.InetAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import javax.sip.RequestEvent;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.core.env.MapPropertySource;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class CascadeDetailsContractTest {
    private final JSONObject input;
    private final CascadePlatformDTO upper;
    private final CascadeChannelDTO binding;
    private final DeviceDTO device;
    private final DeviceChannelDTO channel;
    private final String platform, alias, owner, target;
    private final CascadeChannelManager bindings = mock(CascadeChannelManager.class);
    private final CascadePlatformManager platforms = mock(CascadePlatformManager.class);
    private final CascadeSubscribeManager subscriptions = mock(CascadeSubscribeManager.class);
    private final DeviceManager devices = mock(DeviceManager.class);
    private final DeviceChannelManager channels = mock(DeviceChannelManager.class);
    private final CommandStrategy send = mock(CommandStrategy.class);
    private final ToDevice peer = new ToDevice();
    private final Map<String, Map<String, MessageHandler>> registry = SipRequestProcessorAbstract.MESSAGE_HANDLER_CMD_MAP;
    private final Map<String, Map<String, MessageHandler>> saved = new HashMap<>();
    private final AnnotationConfigApplicationContext ctx = new AnnotationConfigApplicationContext();
    private CascadeQueryHandler queries;

    CascadeDetailsContractTest() throws Exception {
        Path path = Path.of("scripts/backend-regression/cascade-476.json");
        input = JSON.parseObject(Files.readAllBytes(Files.exists(path) ? path : Path.of("..").resolve(path)));
        upper = input.getObject("platform", CascadePlatformDTO.class);
        binding = input.getObject("binding", CascadeChannelDTO.class);
        device = input.getObject("device", DeviceDTO.class);
        channel = input.getObject("channel", DeviceChannelDTO.class);
        platform = upper.getPlatformId();
        alias = binding.getCascadeChannelId();
        owner = device.getDeviceId();
        target = channel.getChannelId();
        for (String key : List.of("Query", "Response")) {
            saved.put(key, registry.containsKey(key) ? new java.util.concurrent.ConcurrentHashMap<>(registry.get(key)) : null);
        }
    }

    @AfterEach
    void cleanup() {
        ctx.close();
        saved.forEach((key, value) -> {
            if (value == null) registry.remove(key);
            else registry.put(key, value);
        });
    }

    private void start(String flag) {
        var settings = new HashMap<String, Object>();
        settings.put("sip.client.enabled", "true");
        if (flag != null) settings.put(input.getString("switch"), flag);
        ctx.getEnvironment().getPropertySources().addFirst(new MapPropertySource("contract", settings));
        when(platforms.getByPlatformId(platform)).thenReturn(upper);
        when(bindings.listByPlatformId(platform)).thenReturn(List.of(binding));
        when(bindings.getByPlatformAndCascadeChannelId(platform, alias)).thenReturn(binding);
        when(bindings.getByPlatformAndChannel(platform, target)).thenReturn(binding);
        when(bindings.forwardingTarget(binding)).thenReturn(DeviceAgreementEnum.GB28181_NVR);
        when(devices.getByDeviceId(owner)).thenReturn(device);
        when(channels.getDtoByDeviceId(owner, target)).thenReturn(channel);
        var sub = input.getObject("subscription", CascadeSubscribeDTO.class);
        when(subscriptions.listActiveByType(SubType.ALARM)).thenReturn(List.of(sub));
        peer.setUserId(owner);
        peer.setIp(device.getIp());
        peer.setPort(device.getPort());
        peer.setTransport("UDP");
        var sessions = mock(DeviceSessionCache.class);
        when(sessions.getToDevice(owner)).thenReturn(peer);
        var factory = mock(CommandStrategyFactory.class);
        when(factory.getStrategy("server", "MESSAGE")).thenReturn(send);
        var supplier = mock(ServerDeviceSupplier.class);
        when(supplier.checkDevice(any())).thenReturn(true);
        when(supplier.getDevice(owner)).thenReturn(mock(Device.class));
        when(supplier.getServerFromDevice()).thenReturn(new FromDevice());
        var client = mock(ClientDeviceSupplier.class);
        var endpoint = new CascadeDeviceSupplier().buildToDevice(upper);
        when(client.getClientFromDevice()).thenReturn(new CascadeDeviceSupplier().buildFromDevice(upper));
        when(client.getDevice(platform)).thenReturn(endpoint);
        when(client.getToDevice(endpoint)).thenReturn(endpoint);
        int index = 0;
        for (Object bean : List.of(platforms, bindings, subscriptions, devices, channels, sessions, factory, supplier, client,
            mock(CascadeRecordRequestManager.class), mock(ChannelArchiveCommand.class))) {
            ctx.getBeanFactory().registerSingleton("dependency" + index++, bean);
        }
        ctx.register(CascadeQueryHandler.class, CascadeDeviceSupplier.class, CascadeInviteAuthorization.class,
            CascadeNotifyPublisher.class, CascadeEventBridge.class, PresetQueryResponseMessageHandler.class,
            ConfigDownloadResponseMessageHandler.class, CascadeQueryDetails.class,
            ClientListenerAdapter.class, ConfigDownloadMessageHandler.class);
        ctx.refresh();
        queries = ctx.getBean(CascadeQueryHandler.class);
    }

    private DeviceConfigDownload config() { return input.getObject("config", DeviceConfigDownload.class); }
    private PresetQuery preset() { return input.getObject("preset", PresetQuery.class); }
    private DeviceQuery catalog() { return input.getObject("catalog", DeviceQuery.class); }

    @Test
    void missingSwitchPreservesLegacyReplies() { legacy(null); }

    @Test
    void disabledSwitchPreservesLegacyReplies() { legacy("false"); }

    @Test
    void invalidSwitchPreservesLegacyReplies() { legacy("yes"); }

    private void legacy(String flag) {
        start(flag);
        channel.setStatus(0);
        assertEquals("ON", queries.onCatalogQuery(platform, catalog()).getDeviceItemList().get(0).getStatus());
        assertEquals(0, queries.onPresetQuery(platform, preset()).getPresetList().getNum());
        assertEquals("OK", queries.onConfigDownloadQuery(platform, config()).getResult());
        var alarms = alarms("flat");
        assertEquals(1, alarms.size());
        assertNull(alarms.get(0).getInfo());
        verifyNoInteractions(devices, channels, send);
    }

    @Test
    void catalogUsesOwnedChannelsAndCurrentStatus() {
        start("true");
        var resp = queries.onCatalogQuery(platform, catalog());
        assertEquals(catalog().getSn(), resp.getSn());
        assertEquals(1, resp.getSumNum());
        assertEquals(alias, resp.getDeviceItemList().get(0).getDeviceId());
        assertEquals("ON", resp.getDeviceItemList().get(0).getStatus());
        channel.setStatus(0);
        assertEquals("OFF", queries.onCatalogQuery(platform, catalog()).getDeviceItemList().get(0).getStatus());
        channel.setStatus(1);
        device.setStatus(0);
        assertEquals("OFF", queries.onCatalogQuery(platform, catalog()).getDeviceItemList().get(0).getStatus());
        channel.setDeviceId(input.getString("other"));
        assertEquals(0, queries.onCatalogQuery(platform, catalog()).getSumNum());
        upper.setEnabled(0);
        assertNull(queries.onCatalogQuery(platform, catalog()));
        verifyNoInteractions(send);
    }

    @Test
    void noFallbackToSuccessForUnmappedOrUnavailableChannels() {
        start("true");
        var own = config();
        own.setDeviceId(upper.getLocalClientId());
        assertEquals("OK", queries.onConfigDownloadQuery(platform, own).getResult());
        assertEquals("DeviceConfig", queries.onConfigDownloadQuery(platform, own).getCmdType());
        var query = preset();
        query.setDeviceId(platform);
        assertEquals(0, queries.onPresetQuery(platform, query).getPresetList().getNum());
        query.setDeviceId(input.getString("other"));
        assertNull(queries.onPresetQuery(platform, query));
        binding.setEnabled(0);
        assertNull(queries.onConfigDownloadQuery(platform, config()));
        binding.setEnabled(1);
        channel.setStatus(0);
        assertNull(queries.onPresetQuery(platform, preset()));
        channel.setStatus(1);
        when(bindings.forwardingTarget(binding)).thenReturn(null);
        assertNull(queries.onPresetQuery(platform, preset()));
        assertNull(queries.onConfigDownloadQuery(input.getString("other"), config()));
        verifyNoInteractions(send);
    }

    private List<DeviceAlarmNotify> alarms(String... names) {
        var sent = new ArrayList<DeviceAlarmNotify>();
        try (var client = mockStatic(ClientCommandSender.class)) {
            client.when(() -> ClientCommandSender.sendAlarmNotify(any(), any(), any())).thenAnswer(call -> {
                ToDevice to = call.getArgument(1);
                assertEquals(platform, to.getUserId());
                sent.add(call.getArgument(2));
                return "sent";
            });
            for (var name : names) {
                var event = input.getJSONObject("alarms").getJSONObject(name);
                if (name.equals("nested")) event = JSON.parseObject(JSON.toJSONString(event.to(DeviceAlarmNotify.class)));
                ctx.publishEvent(new AlarmCreatedEvent(owner, event));
            }
        }
        return sent;
    }

    @Test
    void alarmRetainsSubscriptionAndNeverFallsBackForAChannel() {
        start("true");
        var events = alarms("nested", "flat", "device", "bad", "unmapped", "conflict");
        assertEquals(4, events.size());
        var sent = events.get(0);
        var expected = input.getJSONObject("expected").getObject("alarm", DeviceAlarmNotify.class);
        assertEquals(expected.toString(), sent.toString());
        assertEquals("2", events.get(1).getInfo().getAlarmType());
        assertEquals(upper.getLocalClientId(), events.get(2).getDeviceId());
        assertNull(events.get(3).getInfo());
        binding.setLocalDeviceId(input.getString("other"));
        assertTrue(alarms("nested").isEmpty());
        binding.setLocalDeviceId(owner);
        binding.setEnabled(0);
        assertTrue(alarms("flat").isEmpty());
        binding.setEnabled(1);
        upper.setEnabled(0);
        assertTrue(alarms("nested", "device").isEmpty());
        upper.setEnabled(1);
        when(subscriptions.listActiveByType(SubType.ALARM)).thenReturn(List.of());
        assertTrue(alarms("nested", "device").isEmpty());
    }

    private static RequestEvent inbound(String from, String to, String ip, int port) throws Exception {
        String wire = "MESSAGE sip:" + to + "@" + ip + " SIP/2.0\r\n"
            + "Via: SIP/2.0/UDP " + ip + ":" + port + ";branch=z9hG4bK-476\r\n"
            + "From: <sip:" + from + "@" + ip + ">;tag=qa\r\nTo: <sip:" + to + "@" + ip + ">\r\n"
            + "Call-ID: query-476\r\nCSeq: 1 MESSAGE\r\nMax-Forwards: 70\r\nContent-Length: 0\r\n\r\n";
        var request = (SIPRequest) new MessageFactoryImpl().createRequest(wire);
        var peer = InetAddress.getByName(ip);
        request.setRemoteAddress(peer);
        request.setRemotePort(port);
        request.setPeerPacketSourceAddress(peer);
        request.setPeerPacketSourcePort(port);
        return new RequestEvent(new Object(), null, null, request);
    }

    private void respond(String type, String xml, int port) throws Exception {
        var event = inbound(owner, upper.getLocalClientId(), device.getIp(), port);
        var handler = registry.get("Response").get("MESSAGE_" + type);
        assertNotNull(handler);
        handler.handleWithXml(event, xml);
    }

    @Test
    void matchesOnlyThisPresetReplyAndRewritesUpstreamIdentity() {
        start("true");
        when(send.execute(any())).thenAnswer(invocation -> {
            CommandContext command = invocation.getArgument(0);
            assertSame(peer, command.getToDevice());
            PresetQuery request = (PresetQuery) command.getBody();
            assertEquals(target, request.getDeviceId());
            assertNotEquals(preset().getSn(), request.getSn());
            var response = input.getJSONObject("downstream").getObject("preset", PresetQueryResponse.class);
            response.setSn(request.getSn());
            var good = response.toString();
            response.getPresetList().setNum(0);
            response.getPresetList().setItems(List.of());
            respond("PresetQuery", response.toString(), device.getPort() + 1);
            response.setSn(input.getString("other"));
            respond("PresetQuery", response.toString(), device.getPort());
            response.setSn(request.getSn());
            response.setDeviceId(input.getString("other"));
            respond("PresetQuery", response.toString(), device.getPort());
            respond("PresetQuery", good, device.getPort());
            response.setDeviceId(target);
            respond("PresetQuery", response.toString(), device.getPort());
            return "sent";
        });
        var reply = queries.onPresetQuery(platform, preset());
        var expected = input.getJSONObject("expected").getObject("preset", PresetQueryResponse.class);
        assertNotNull(reply);
        assertEquals(expected.toString(), reply.toString());
        verify(send).execute(any());
    }

    @Test
    void usesDownstreamConfigResultIncludingRefusal() {
        start("true");
        var keys = List.of("config", "rejected").iterator();
        when(send.execute(any())).thenAnswer(invocation -> {
            CommandContext command = invocation.getArgument(0);
            DeviceConfigDownload request = (DeviceConfigDownload) command.getBody();
            assertEquals(target, request.getDeviceId());
            assertEquals(config().getConfigType(), request.getConfigType());
            assertNotEquals(config().getSn(), request.getSn());
            var reply = input.getJSONObject("downstream").getObject(keys.next(), DeviceConfigDownloadResponse.class);
            reply.setSn(request.getSn());
            respond("ConfigDownload", reply.toString(), device.getPort());
            return "sent";
        });
        for (String key : List.of("config", "rejected")) {
            var expected = input.getJSONObject("expected").getJSONObject(key);
            var reply = queries.onConfigDownloadQuery(platform, config());
            assertNotNull(reply);
            assertEquals(expected.getString("result"), reply.getResult());
            assertEquals(expected.getString("cmdType"), reply.getCmdType());
            assertEquals(expected.getString("deviceId"), reply.getDeviceId());
            assertEquals(expected.getString("sn"), reply.getSn());
            assertEquals(expected.to(DeviceConfigResponse.class).toString(), reply.toString());
        }
        verify(send, times(2)).execute(any());
    }

    @Test
    void sendFailureAndMappingRevocationCannotDisclosePresets() {
        start("true");
        when(send.execute(any())).thenThrow(new IllegalStateException()).thenReturn(null).thenAnswer(invocation -> {
            CommandContext command = invocation.getArgument(0);
            var reply = input.getJSONObject("downstream").getObject("preset", PresetQueryResponse.class);
            reply.setSn(((PresetQuery) command.getBody()).getSn());
            respond("PresetQuery", reply.toString(), device.getPort());
            binding.setEnabled(0);
            return "sent";
        });
        assertNull(queries.onConfigDownloadQuery(platform, config()));
        assertNull(queries.onPresetQuery(platform, preset()));
        assertNull(queries.onPresetQuery(platform, preset()));
        verify(send, times(3)).execute(any());
    }
    @Test
    void deviceLevelBindingsNeedAuthoritativeOwnershipButNoSyntheticChannelRow() {
        start("true");
        var self = input.getObject("selfBinding", CascadeChannelDTO.class);
        when(bindings.listByPlatformId(platform)).thenReturn(List.of(self));
        when(bindings.getByPlatformAndCascadeChannelId(platform, alias)).thenReturn(self);
        for (var model : List.of("asset", "ipc")) {
            var single = input.getObject(model, DeviceDTO.class);
            when(devices.getByDeviceId(owner)).thenReturn(single);
            when(bindings.forwardingTarget(self)).thenReturn(DeviceAgreementEnum.getByType(single.getType()));
            assertEquals("ON", queries.onCatalogQuery(platform, catalog()).getDeviceItemList().get(0).getStatus());
            single.setStatus(0);
            assertEquals("OFF", queries.onCatalogQuery(platform, catalog()).getDeviceItemList().get(0).getStatus());
            single.setStatus(1);
            if (model.equals("asset")) assertNull(queries.onPresetQuery(platform, preset()));
        }
        when(bindings.forwardingTarget(self)).thenReturn(null);
        assertEquals(0, queries.onCatalogQuery(platform, catalog()).getSumNum());
        verifyNoInteractions(send);
    }

    @Test
    void realSdkRoutesOnlyAnAuthorizedUpperAndSerializesOneReply() throws Exception {
        start("true");
        var ingress = registry.get("Query").get("MESSAGE_ConfigDownload");
        assertNotNull(ingress);
        String local = upper.getLocalClientId(), ip = upper.getPlatformIp();
        int port = upper.getPlatformPort();
        String xml = config().toString();
        when(send.execute(any())).thenAnswer(invocation -> {
            CommandContext command = invocation.getArgument(0);
            var request = (DeviceConfigDownload) command.getBody();
            var result = input.getJSONObject("downstream").getObject("rejected", DeviceConfigDownloadResponse.class);
            result.setSn(request.getSn());
            respond("ConfigDownload", result.toString(), device.getPort());
            return "sent";
        });
        var sent = new ArrayList<DeviceConfigResponse>();
        try (var client = mockStatic(ClientCommandSender.class)) {
            client.when(() -> ClientCommandSender.sendDeviceConfigCommand(any(), any(), any())).thenAnswer(call -> {
                FromDevice from = call.getArgument(0);
                ToDevice to = call.getArgument(1);
                assertEquals(local, from.getUserId());
                assertEquals(platform, to.getUserId());
                assertEquals(ip, to.getIp());
                assertEquals(port, to.getPort());
                sent.add(call.getArgument(2));
                return "sent";
            });
            ingress.handleWithXml(inbound(platform, local, ip, port + 1), xml);
            ingress.handleWithXml(inbound(platform, input.getString("other"), ip, port), xml);
            ingress.handleWithXml(inbound(platform, local, device.getIp(), port), xml);
            upper.setRegisterStatus(0);
            ingress.handleWithXml(inbound(platform, local, ip, port), xml);
            verifyNoInteractions(send);
            assertTrue(sent.isEmpty());
            upper.setRegisterStatus(1);
            when(devices.getByDeviceId(platform)).thenReturn(device);
            ingress.handleWithXml(inbound(platform, local, ip, port), xml);
            verifyNoInteractions(send);
            assertTrue(sent.isEmpty());
            when(devices.getByDeviceId(platform)).thenReturn(null);
            ingress.handleWithXml(inbound(platform, local, ip, port), xml);
            verify(send).execute(any());
            assertEquals(1, sent.size());
            var expected = input.getJSONObject("expected").getObject("rejected", DeviceConfigResponse.class);
            assertEquals(expected.toString(), sent.get(0).toString());
        }
    }

    @Test
    void interruptedRequestReleasesItsSlotAndLateResponsesAreIgnored() throws Exception {
        start("true");
        var late = input.getJSONObject("downstream").getObject("rejected", DeviceConfigDownloadResponse.class);
        when(send.execute(any())).thenAnswer(call -> {
            CommandContext command = call.getArgument(0);
            late.setSn(((DeviceConfigDownload) command.getBody()).getSn());
            Thread.currentThread().interrupt();
            return "sent";
        }).thenAnswer(call -> {
            CommandContext command = call.getArgument(0);
            var current = input.getJSONObject("downstream").getObject("config", DeviceConfigDownloadResponse.class);
            current.setSn(((DeviceConfigDownload) command.getBody()).getSn());
            assertNotEquals(late.getSn(), current.getSn());
            respond("ConfigDownload", late.toString(), device.getPort());
            respond("ConfigDownload", current.toString(), device.getPort());
            return "sent";
        });
        try {
            assertNull(queries.onConfigDownloadQuery(platform, config()));
            assertTrue(Thread.currentThread().isInterrupted());
        } finally {
            Thread.interrupted();
        }
        respond("ConfigDownload", late.toString(), device.getPort());
        assertEquals("OK", queries.onConfigDownloadQuery(platform, config()).getResult());
        var exchange = ctx.getBean(CascadeQueryExchange.class);
        var pending = (Map<?, ?>) org.springframework.test.util.ReflectionTestUtils.getField(exchange, "pending");
        assertTrue(pending.isEmpty());
    }

    @Test
    void invalidOrPartialResponsesDoNotBecomeEmptySuccess() {
        start("true");
        when(send.execute(any())).thenAnswer(call -> {
            CommandContext command = call.getArgument(0);
            var request = (PresetQuery) command.getBody();
            var result = input.getJSONObject("downstream").getObject("preset", PresetQueryResponse.class);
            result.setSn(request.getSn());
            result.getPresetList().setNum(1);
            respond("PresetQuery", result.toString(), device.getPort());
            return "sent";
        }).thenAnswer(call -> {
            CommandContext command = call.getArgument(0);
            var request = (DeviceConfigDownload) command.getBody();
            var result = input.getJSONObject("downstream").getObject("config", DeviceConfigDownloadResponse.class);
            result.setSn(request.getSn());
            result.setResult(null);
            respond("ConfigDownload", result.toString(), device.getPort());
            return "sent";
        });
        assertNull(queries.onPresetQuery(platform, preset()));
        assertNull(queries.onConfigDownloadQuery(platform, config()));
        verify(send, times(2)).execute(any());
    }

    @Test
    void rejectsAmbiguousCatalogAndUnavailableDownstream() {
        start("true");
        when(bindings.listByPlatformId(platform)).thenReturn(List.of(binding, binding));
        assertEquals(0, queries.onCatalogQuery(platform, catalog()).getSumNum());
        when(channels.getDtoByDeviceId(owner, target)).thenReturn(null);
        assertNull(queries.onPresetQuery(platform, preset()));
        when(channels.getDtoByDeviceId(owner, target)).thenReturn(channel);
        var incomplete = config();
        incomplete.setConfigType(null);
        assertNull(queries.onConfigDownloadQuery(platform, incomplete));
        peer.setUserId(input.getString("other"));
        assertNull(queries.onPresetQuery(platform, preset()));
        when(ctx.getBean(DeviceSessionCache.class).getToDevice(owner)).thenReturn(null);
        assertNull(queries.onConfigDownloadQuery(platform, config()));
        verifyNoInteractions(send);
    }

    @Test
    void emptyPresetListRequiresAnExplicitZeroFromTheDevice() {
        start("true");
        when(send.execute(any())).thenAnswer(call -> {
            CommandContext command = call.getArgument(0);
            var request = (PresetQuery) command.getBody();
            var result = input.getJSONObject("downstream").getObject("preset", PresetQueryResponse.class);
            result.setSn(request.getSn());
            result.getPresetList().setItems(List.of());
            result.getPresetList().setNum(0);
            respond("PresetQuery", result.toString(), device.getPort());
            return "sent";
        });
        var result = queries.onPresetQuery(platform, preset());
        assertNotNull(result);
        assertEquals(0, result.getPresetList().getNum());
        assertTrue(result.getPresetList().getItems().isEmpty());
        verify(send).execute(any());
    }
}
