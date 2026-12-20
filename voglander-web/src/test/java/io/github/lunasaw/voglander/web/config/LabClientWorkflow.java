package io.github.lunasaw.voglander.web.config;

import static io.github.lunasaw.voglander.manager.manager.RuntimeSettingsManager.Definition.PROTOCOL_LAB_ENABLED;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.util.ReflectionTestUtils.*;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.Proxy;
import java.net.URI;
import java.net.URL;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.Function;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONObject;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import io.github.lunasaw.gb28181.common.entity.control.*;
import io.github.lunasaw.gb28181.common.entity.mansrtsp.ManSrtspParser;
import io.github.lunasaw.gb28181.common.entity.query.DeviceAlarmQuery;
import io.github.lunasaw.gb28181.common.entity.query.DeviceConfigDownload;
import io.github.lunasaw.gb28181.common.entity.query.DeviceRecordQuery;
import io.github.lunasaw.gb28181.common.entity.response.DeviceResponse;
import io.github.lunasaw.gb28181.common.transmit.cmd.CommandContext;
import io.github.lunasaw.gb28181.common.transmit.cmd.CommandStrategy;
import io.github.lunasaw.gb28181.common.transmit.cmd.CommandStrategyFactory;
import io.github.lunasaw.gbproxy.client.eventbus.event.ClientInfoEvent;
import io.github.lunasaw.gbproxy.client.transmit.cmd.ClientCommandSender;
import io.github.lunasaw.gbproxy.server.transmit.cmd.DeviceSessionCache;
import io.github.lunasaw.sip.common.entity.FromDevice;
import io.github.lunasaw.sip.common.entity.ToDevice;
import io.github.lunasaw.sip.common.service.ServerDeviceSupplier;
import io.github.lunasaw.sipgateway.core.api.CommandHandler;
import io.github.lunasaw.sipgateway.core.api.envelope.GatewayCommand;
import io.github.lunasaw.sipgateway.core.api.envelope.GatewayCommandResult;
import io.github.lunasaw.sipgateway.core.core.CommandHandlerRegistry;
import io.github.lunasaw.voglander.client.domain.event.DeviceEvent;
import io.github.lunasaw.voglander.client.service.device.Gb28181DeviceCommandService;
import io.github.lunasaw.voglander.common.constant.device.DeviceConstant;
import io.github.lunasaw.voglander.common.constant.device.SubscriptionConstant;
import io.github.lunasaw.voglander.common.constant.media.MediaSessionConstant;
import io.github.lunasaw.voglander.common.enums.DeviceAgreementEnum;
import io.github.lunasaw.voglander.common.event.SseRelayEvent;
import io.github.lunasaw.voglander.intergration.wrapper.gb28181.command.Gb28181CommandType;
import io.github.lunasaw.voglander.intergration.wrapper.gb28181.config.properties.VoglanderSipClientProperties;
import io.github.lunasaw.voglander.intergration.wrapper.gb28181.config.properties.VoglanderSipServerProperties;
import io.github.lunasaw.voglander.intergration.wrapper.gb28181.handler.Gb28181ProtocolHandler;
import io.github.lunasaw.voglander.intergration.wrapper.gb28181.lab.*;
import io.github.lunasaw.voglander.intergration.wrapper.gb28181.server.command.AbstractVoglanderServerCommand;
import io.github.lunasaw.voglander.intergration.wrapper.gb28181.server.command.ArchiveInfoTransport;
import io.github.lunasaw.voglander.intergration.wrapper.gb28181.server.command.alarm.VoglanderServerAlarmCommand;
import io.github.lunasaw.voglander.intergration.wrapper.gb28181.server.command.config.VoglanderServerConfigCommand;
import io.github.lunasaw.voglander.intergration.wrapper.gb28181.server.command.guard.VoglanderServerGuardCommand;
import io.github.lunasaw.voglander.intergration.wrapper.gb28181.server.command.ptz.ChannelPresetSipAdapter;
import io.github.lunasaw.voglander.intergration.wrapper.gb28181.server.command.ptz.VoglanderServerPtzCommand;
import io.github.lunasaw.voglander.intergration.wrapper.gb28181.server.command.record.VoglanderServerRecordCommand;
import io.github.lunasaw.voglander.intergration.wrapper.gb28181.server.command.subscribe.VoglanderServerSubscribeCommand;
import io.github.lunasaw.voglander.manager.assembler.AlarmAssembler;
import io.github.lunasaw.voglander.manager.domaon.dto.DeviceChannelDTO;
import io.github.lunasaw.voglander.manager.domaon.dto.DeviceDTO;
import io.github.lunasaw.voglander.manager.domaon.dto.DeviceQueryDTO;
import io.github.lunasaw.voglander.manager.domaon.dto.DeviceSubscriptionDTO;
import io.github.lunasaw.voglander.manager.domaon.dto.MediaSessionDTO;
import io.github.lunasaw.voglander.manager.domaon.dto.UserDTO;
import io.github.lunasaw.voglander.manager.manager.AlarmManager;
import io.github.lunasaw.voglander.manager.manager.DeviceChannelManager;
import io.github.lunasaw.voglander.manager.manager.DeviceManager;
import io.github.lunasaw.voglander.manager.manager.DeviceSubscriptionManager;
import io.github.lunasaw.voglander.manager.manager.MediaSessionManager;
import io.github.lunasaw.voglander.manager.manager.RuntimeSettingsManager;
import io.github.lunasaw.voglander.manager.service.AlarmService;
import io.github.lunasaw.voglander.manager.service.AuthService;
import io.github.lunasaw.voglander.repository.entity.AlarmDO;
import io.github.lunasaw.voglander.service.command.impl.GbDeviceCommandService;
import io.github.lunasaw.voglander.service.live.MediaPlayService;
import io.github.lunasaw.voglander.service.live.dto.LivePlayDTO;
import io.github.lunasaw.voglander.service.subscription.DeviceSubscriptionService;
import io.github.lunasaw.voglander.web.api.alarm.assembler.AlarmWebAssembler;
import io.github.lunasaw.voglander.web.api.alarm.controller.AlarmController;
import io.github.lunasaw.voglander.web.api.device.DeviceController;
import io.github.lunasaw.voglander.web.api.device.DeviceSubscriptionController;
import io.github.lunasaw.voglander.web.api.device.assembler.DeviceWebAssembler;
import io.github.lunasaw.voglander.web.api.device.controller.DeviceCmdController;
import io.github.lunasaw.voglander.web.api.lab.controller.LabClientController;
import io.github.lunasaw.voglander.web.api.lab.controller.ManagedGbPlatformController;
import io.github.lunasaw.voglander.web.api.live.controller.PlaybackController;
import io.github.lunasaw.voglander.web.api.ptz.assembler.PtzWebAssembler;
import io.github.lunasaw.voglander.web.api.ptz.controller.PtzController;
import io.github.lunasaw.voglander.web.exception.GlobalExceptionHandler;
import io.github.lunasaw.voglander.web.filter.RepeatableFilter;
import io.github.lunasaw.voglander.web.filter.TraceFilter;
import io.github.lunasaw.voglander.web.interceptor.JwtAuthInterceptor;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.BeanUtils;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.servlet.HandlerInterceptor;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;

/** Real lab guards, command assemblies, state holders, timer logic and asynchronous FLV writer. */
class LabClientWorkflow {
    private static final String DEVICE = "34020000001320000011";
    private final AuthService auth = mock(AuthService.class);
    private final VoglanderSipClientProperties client = new VoglanderSipClientProperties();
    private final LabChannelHolder channels = new LabChannelHolder();
    private final LabSessionHolder identities = new LabSessionHolder();
    private final LabCommandState commands = new LabCommandState();
    private final LabPushProperties properties = new LabPushProperties();
    private final LabMediaPushService push = new LabMediaPushService(properties, client, mock(ApplicationEventPublisher.class));
    private final LabClientController controller = new LabClientController();
    private final ScheduledExecutorService timer = mock(ScheduledExecutorService.class);
    private final ScheduledFuture<?> task = mock(ScheduledFuture.class);
    private final List<String> sent = new ArrayList<>();
    private final List<Integer> registrations = new ArrayList<>();
    private final List<Integer> catalogs = new ArrayList<>();
    private RuntimeSettingsManager.Value state = new RuntimeSettingsManager.Value(true, 1, Instant.EPOCH);
    private ProtocolLabRuntimeSettings settings;
    private LabKeepaliveScheduler keepalive;

    @BeforeEach
    void setup() throws Exception {
        var admin = new UserDTO();
        admin.setId(1L);
        admin.setStatus(1);
        admin.setPermissions(List.of("Device:Cmd:Live", "Device:Cmd:Ptz", "Device:Cmd:Alarm"));
        var member = new UserDTO();
        member.setId(2L);
        member.setStatus(1);
        when(auth.getUserByToken("synthetic")).thenReturn(admin);
        when(auth.getUserByToken("member")).thenReturn(member);
        var runtime = mock(RuntimeSettingsManager.class);
        when(runtime.read(PROTOCOL_LAB_ENABLED)).thenAnswer(i -> Optional.of(state));
        when(runtime.compareAndSet(eq(PROTOCOL_LAB_ENABLED), anyBoolean(), anyLong())).thenAnswer(i -> {
            if (state.version() != i.getArgument(2, Long.class)) return Optional.empty();
            state = new RuntimeSettingsManager.Value(i.getArgument(1), state.version() + 1, Instant.EPOCH);
            return Optional.of(state);
        });
        var providers = new StaticListableBeanFactory();
        settings = new ProtocolLabRuntimeSettings(auth, providers.getBeanProvider(LabMediaPushService.class),
            providers.getBeanProvider(LabKeepaliveScheduler.class), providers.getBeanProvider(LabSipClient.class),
            true, "target/mock-lab", runtime);
        client.setClientId(DEVICE);
        client.setPassword("synthetic");
        properties.setAuto(false);
        properties.setZlmMode(false);
        invokeMethod(push, "initRuntime");
        var server = new VoglanderSipServerProperties();
        var sip = new LabSipClient(client, server, identities, channels);
        doReturn(task).when(timer).scheduleWithFixedDelay(any(), eq(0L), eq(30L), eq(TimeUnit.SECONDS));
        keepalive = BeanUtils.instantiateClass(LabKeepaliveScheduler.class
            .getDeclaredConstructor(LabSipClient.class, ScheduledExecutorService.class), sip, timer);
        setField(controller, "clientProps", client);
        setField(controller, "serverProps", server);
        setField(controller, "pushProps", properties);
        setField(controller, "labMediaPushService", push);
        setField(controller, "labChannelHolder", channels);
        setField(controller, "labSessionHolder", identities);
        setField(controller, "commandState", commands);
        setField(controller, "labSipClient", sip);
        setField(controller, "labKeepaliveScheduler", keepalive);
    }

    private MediaReplay replay(Object... endpoints) throws Exception {
        class Guards extends InterceptorRegistry {
            HandlerInterceptor lab() {
                settings.addInterceptors(this);
                return (HandlerInterceptor) getInterceptors().get(0);
            }
        }
        var mvc = MockMvcBuilders.standaloneSetup(endpoints)
            .addInterceptors(new Guards().lab())
            .addInterceptors(new JwtAuthInterceptor(auth)).setControllerAdvice(new GlobalExceptionHandler())
            .addFilters(new TraceFilter(), new RepeatableFilter()).build();
        var replay = new MediaReplay(mvc);
        replay.bind("qaMemberToken", "member");
        return replay;
    }

    private Object dispatch(org.mockito.invocation.InvocationOnMock call) {
        String method = call.getMethod().getName();
        assertEquals(DEVICE, call.getArgument(0, FromDevice.class).getUserId());
        assertEquals("127.0.0.1", call.getArgument(1, ToDevice.class).getIp());
        sent.add(method);
        switch (method) {
            case "sendRegisterCommand" -> registrations.add(call.getArgument(2));
            case "sendCatalogCommand" -> {
                var catalog = call.getArgument(2, DeviceResponse.class);
                assertEquals(catalog.getSumNum(), catalog.getDeviceItemList().size());
                catalogs.add(catalog.getSumNum());
            }
            case "sendKeepaliveCommand", "sendDeviceInfoCommand", "sendAlarmCommand" -> { }
            default -> throw new AssertionError(method);
        }
        return method;
    }

    void anonymousRequestsCannotDispatch() throws Exception {
        var replay = replay(controller);
        try (var sip = mockStatic(ClientCommandSender.class, this::dispatch)) {
            for (int n = 1; n <= 14; n++) replay.run(9147859, n);
            sip.verifyNoInteractions();
        }
        verifyNoInteractions(timer);
        assertNull(identities.current());
        assertEquals("IDLE", push.status().getState());
        replay.verify(14, 14, 56);
    }

    void clientDispatchAndMissingInvite() throws Exception {
        var replay = replay(controller);
        try (var sip = mockStatic(ClientCommandSender.class, this::dispatch)) {
            for (int n = 2; n <= 16; n++) {
                replay.run(9147887, n);
                if (n == 5) assertTrue(keepalive.isEnabled());
                if (n == 6) assertFalse(keepalive.isEnabled());
            }
        }
        assertEquals(List.of("sendRegisterCommand", "sendKeepaliveCommand", "sendCatalogCommand",
            "sendDeviceInfoCommand", "sendAlarmCommand", "sendRegisterCommand"), sent);
        assertEquals(List.of(300, 0), registrations);
        assertEquals(List.of(1), catalogs);
        verify(task).cancel(false);
        assertNull(identities.current());
        assertEquals("IDLE", push.status().getState());
        replay.verify(15, 14, 47);
    }

    void registerPublishAndUnregister() throws Exception {
        var replay = replay(controller);
        try (var sip = mockStatic(ClientCommandSender.class, this::dispatch)) {
            for (int n : List.of(2, 8, 10)) replay.run(9148017, n);
            assertEquals(4, channels.current().getCount());
            assertTrue(channels.ownsChannel(DEVICE, channels.channelIdOf(DEVICE, 4)));
            assertFalse(channels.ownsChannel(DEVICE, channels.channelIdOf(DEVICE, 5)));
            replay.run(9148024, 4);
        }
        assertEquals(List.of(3600, 0), registrations);
        assertEquals(List.of(4), catalogs);
        assertNull(identities.current());
        replay.verify(4, 4, 12);
    }

    void platformTimelineMediaAndDisable() throws Exception {
        var sessions = mock(MediaPlayService.class);
        var sender = mock(Gb28181DeviceCommandService.class);
        var platform = new ManagedGbPlatformController(sender, sessions, client, channels, push);
        setField(settings, "managed", platform);
        var active = new AtomicReference<String>();
        when(sessions.startLive(any())).thenAnswer(i -> {
            var input = i.getArgument(0, io.github.lunasaw.voglander.service.live.dto.LiveStartDTO.class);
            var result = new LivePlayDTO();
            result.setStreamId("gb_live_" + input.getDeviceId() + "_" + input.getChannelId());
            assertNull(active.getAndSet(result.getStreamId()));
            return result;
        });
        doAnswer(i -> {
            assertEquals(active.getAndSet(null), i.getArgument(0));
            return null;
        }).when(sessions).closeStream(anyString());

        // Block the asynchronous writer's external connection before collecting the first request.
        var source = mock(URI.class);
        var url = mock(URL.class);
        var peer = mock(HttpURLConnection.class);
        byte[] bytes = {'F', 'L', 'V', 1, 1, 0, 0, 0, 9, 0, 0, 0, 0};
        when(source.toURL()).thenReturn(url);
        when(url.openConnection(Proxy.NO_PROXY)).thenReturn(peer);
        when(peer.getResponseCode()).thenReturn(200);
        when(peer.getInputStream()).thenReturn(new ByteArrayInputStream(bytes));
        setField(platform, "loopbackFlv", source);
        var replay = replay(platform);
        for (int n = 1; n <= 9; n++) replay.run(9149239, n);
        verifyNoInteractions(sender, sessions, peer);
        for (var device : List.of("other", DEVICE)) {
            invokeMethod(platform, "observed", new SseRelayEvent("device.catalog",
                Map.of("deviceId", device, "count", 4, "unlisted", true)));
        }
        for (int n = 10; n <= 13; n++) replay.run(9149239, n);
        assertArrayEquals(bytes, replay.lastBytes());
        verify(sessions).keepAlive(active.get());
        verify(peer).disconnect();
        replay.run(9149239, 14);
        assertNull(active.get());
        replay.run(9149239, 15);
        var lock = (java.util.concurrent.locks.ReentrantReadWriteLock) getField(settings, "lock");
        assertEquals(0, lock.getReadHoldCount(), "lab request still active after asynchronous delivery");
        settings.updateRuntime("Bearer synthetic", false, 1);
        for (int n = 16; n <= 18; n++) replay.run(9149239, n);
        settings.updateRuntime("Bearer synthetic", true, 2);
        replay.run(9149239, 19);
        verify(sessions).startLive(any());
        verify(sessions).closeStream(anyString());
        verifyNoMoreInteractions(sender, sessions);
        replay.verify(19, 3, 66);
    }

    @SuppressWarnings("unchecked")
    void pushProcessStatusAndStop(@TempDir Path tmp) throws Exception {
        properties.setAllowedRoot(tmp.toString());
        properties.setMediaFile(Files.createFile(tmp.resolve("media.mp4")).toString());
        properties.setFfmpegPath(tmp.resolve("mock-only").toString());
        var target = new LabInviteTarget("mock-invite", DEVICE, "127.0.0.1", 21001, "0100000001", "UDP", "Play", "ctx", null);
        ((AtomicReference<LabInviteTarget>) getField(push, "lastTarget")).set(target);
        var replay = replay(controller);
        replay.bind("gbCall", target.getCallId());
        var process = mock(Process.class);
        when(process.isAlive()).thenReturn(true);
        when(process.getInputStream()).thenReturn(InputStream.nullInputStream());
        when(process.waitFor(2, TimeUnit.SECONDS)).thenReturn(true);
        try (var builders = mockConstruction(ProcessBuilder.class, (builder, ctx) -> {
            when(builder.redirectErrorStream(true)).thenReturn(builder);
            when(builder.start()).thenReturn(process);
        })) {
            var result = replay.run(9148021, 9);
            assertEquals(1, builders.constructed().size());
            replay.bind("startedAt", result.getJSONObject("data").getString("startMs"));
            for (int n = 10; n <= 12; n++) replay.run(9148021, n);
            verify(builders.constructed().get(0)).start();
        }
        verify(process).destroy();
        verify(process, never()).destroyForcibly();
        assertEquals("IDLE", push.status().getState());
        replay.verify(4, 3, 12);
    }

    void playbackCommandReadback() throws Exception {
        var playback = new PlaybackController();
        var service = new GbDeviceCommandService();
        var archive = mock(ArchiveInfoTransport.class);
        var sessions = mock(MediaSessionManager.class);
        setField(service, "archiveControl", archive);
        setField(service, "mediaSessionManager", sessions);
        setField(playback, "deviceCommandService", service);
        var listener = new LabPlaybackControlListener(commands, client, channels);
        var session = new MediaSessionDTO();
        session.setStreamId("gb_back_" + UUID.randomUUID().toString().replace("-", ""));
        session.setDeviceId(DEVICE);
        session.setCallId("mock-call");
        session.setSessionType(MediaSessionConstant.Type.PLAYBACK);
        when(sessions.getByStreamId(session.getStreamId())).thenReturn(session);
        when(archive.send(eq(session.getCallId()), anyString(), eq(7))).thenAnswer(i -> {
            String body = i.getArgument(1);
            listener.onInfo(new ClientInfoEvent(this, channels.channelIdOf(DEVICE, 1), body,
                "Application/MANSRTSP", ManSrtspParser.parse(body)));
            return CompletableFuture.completedFuture(200);
        });
        var replay = replay(controller, playback);
        replay.bind("gbStream", session.getStreamId());
        for (int n : List.of(5, 7, 13, 15)) {
            replay.run(9148022, n);
            var data = replay.run(9148022, n + 1).getJSONObject("data");
            replay.bind("prevSeq", data.getJSONObject("playback").getString("sequence"));
        }
        verify(archive, times(4)).send(eq(session.getCallId()), anyString(), eq(7));
        replay.verify(8, 2, 24);
    }

    /** Route candidate command envelopes to the local lab listeners. No SIP stack or device is started. */
    private final class DeviceLoop {
        private final String platform = new VoglanderSipServerProperties().getServerId();
        private final ApplicationEventPublisher events = mock(ApplicationEventPublisher.class);
        private final LabControlListener control = new LabControlListener(events, commands, channels, client);
        private final CommandHandlerRegistry registry = mock(CommandHandlerRegistry.class);
        private final DeviceManager devices = mock(DeviceManager.class);
        private final DeviceChannelManager catalogs = mock(DeviceChannelManager.class);
        private final DeviceSubscriptionManager subscriptions = mock(DeviceSubscriptionManager.class);
        private final GbDeviceCommandService service = new GbDeviceCommandService();
        private final DeviceController reads = new DeviceController();
        private final DeviceDTO row = new DeviceDTO();

        DeviceLoop() {
            row.setDeviceId(DEVICE);
            row.setStatus(DeviceConstant.Status.ONLINE);
            row.setType(DeviceAgreementEnum.GB28181_IPC.getType());
            row.setExtendInfo(new DeviceDTO.ExtendInfo());
            when(devices.getDtoByDeviceId(DEVICE)).thenReturn(row);
            when(devices.listDeviceDTO(any())).thenAnswer(i -> {
                assertEquals(DEVICE, i.getArgument(0, DeviceDTO.class).getDeviceId());
                return List.of(row);
            });
            when(devices.getPage(any(DeviceQueryDTO.class), anyInt(), anyInt())).thenAnswer(i -> {
                assertEquals(DEVICE, i.getArgument(0, DeviceQueryDTO.class).getDeviceId());
                return new Page<DeviceDTO>(1, 10, 1).setRecords(List.of(row));
            });
            setField(reads, "deviceManager", devices);
            setField(reads, "deviceChannelManager", catalogs);
            setField(reads, "deviceSubscriptionManager", subscriptions);
            setField(reads, "deviceWebAssembler", new DeviceWebAssembler());
            setField(service, "deviceChannelManager", catalogs);
        }

        void wire(String field, AbstractVoglanderServerCommand outbound) {
            outbound.commandHandlerRegistry = registry;
            setField(service, field, outbound);
        }

        void route(String type, Function<GatewayCommand, String> deliver) {
            var handler = mock(CommandHandler.class);
            when(registry.require(type)).thenReturn(handler);
            when(handler.handle(any())).thenAnswer(i -> {
                var cmd = i.getArgument(0, GatewayCommand.class);
                assertEquals(type, cmd.type());
                if (!type.equals(Gb28181CommandType.SUBSCRIBE_UNSUBSCRIBE.type())) assertEquals(DEVICE, cmd.deviceId());
                return new GatewayCommandResult(deliver.apply(cmd), type, "mock-node");
            });
        }

        PtzController ptz() {
            var api = new PtzController();
            setField(api, "deviceCommandService", service);
            setField(api, "gbCommandService", service);
            setField(api, "ptzWebAssembler", new PtzWebAssembler());
            wire("ptzCommand", new VoglanderServerPtzCommand());
            when(catalogs.getDtoByDeviceId(DEVICE, channels.channelIdOf(DEVICE, 1))).thenReturn(new DeviceChannelDTO());
            var session = mock(DeviceSessionCache.class);
            when(session.getToDevice(DEVICE)).thenReturn(mock(ToDevice.class));
            var factory = mock(CommandStrategyFactory.class);
            var messages = mock(CommandStrategy.class);
            when(factory.getStrategy("server", "MESSAGE")).thenReturn(messages);
            when(messages.execute(any())).thenAnswer(i -> {
                var body = i.getArgument(0, CommandContext.class).getBody();
                control.onPtzControl(platform, assertInstanceOf(DeviceControlPtz.class, body));
                return UUID.randomUUID().toString();
            });
            var beans = new DefaultListableBeanFactory();
            beans.registerSingleton("sessions", session);
            beans.registerSingleton("factory", factory);
            var adapter = new ChannelPresetSipAdapter(beans.getBeanProvider(DeviceSessionCache.class),
                beans.getBeanProvider(CommandStrategyFactory.class), mock(ServerDeviceSupplier.class));
            route(ChannelPresetSipAdapter.PTZ_TYPE, adapter::sendPtz);
            route(ChannelPresetSipAdapter.TYPE, adapter::send);
            return api;
        }

        DeviceSubscriptionController subscription() {
            var api = new DeviceSubscriptionController();
            var outbound = new VoglanderServerSubscribeCommand();
            outbound.commandHandlerRegistry = registry;
            var svc = new DeviceSubscriptionService();
            setField(svc, "deviceManager", devices);
            setField(svc, "subscriptionManager", subscriptions);
            setField(svc, "subscribeCommand", outbound);
            setField(svc, "subscriptionEnabled", true);
            setField(svc, "defaultExpires", SubscriptionConstant.DEFAULT_EXPIRES);
            setField(api, "subscriptionService", svc);

            var record = new DeviceSubscriptionDTO();
            var type = SubscriptionConstant.Type.CATALOG;
            when(subscriptions.upsertIntent(eq(DEVICE), eq(type), anyBoolean())).thenAnswer(i -> {
                record.setDeviceId(i.getArgument(0));
                record.setSubType(i.getArgument(1, SubscriptionConstant.Type.class).name());
                record.setEnabled(i.getArgument(2, Boolean.class) ? 1 : 0);
                return 1L;
            });
            doAnswer(i -> {
                record.setCallId(i.getArgument(2));
                return null;
            }).when(subscriptions).markActive(eq(DEVICE), eq(type), anyString(), eq(SubscriptionConstant.DEFAULT_EXPIRES));
            when(subscriptions.getByDeviceAndType(DEVICE, type)).thenReturn(record);
            when(subscriptions.listByDeviceIds(List.of(DEVICE))).thenReturn(List.of(record));

            // The internal dialog holder is package-private. Keep the real listener, mock only timed pushes.
            var ctor = LabSubscribeListener.class.getDeclaredConstructors()[0];
            var listener = (LabSubscribeListener) BeanUtils.instantiateClass(ctor, mock(LabSubscribePushService.class),
                commands, BeanUtils.instantiateClass(ctor.getParameterTypes()[2]));
            var call = UUID.randomUUID().toString();
            route(Gb28181CommandType.SUBSCRIBE_CATALOG.type(), cmd -> {
                listener.onCatalogSubscribe(platform, (Integer) cmd.payload().get("expires"), null);
                return call;
            });
            route(Gb28181CommandType.SUBSCRIBE_UNSUBSCRIBE.type(), cmd -> {
                assertEquals(call, cmd.payload().get("callId"));
                assertEquals(call, cmd.deviceId());
                listener.onCatalogSubscribe(platform, 0, null);
                return call;
            });
            return api;
        }
    }

    void ptzPresetsAndCatalogSubscription() throws Exception {
        var loop = new DeviceLoop();
        var replay = replay(controller, loop.ptz(), loop.subscription(), loop.reads);
        for (int n : List.of(2, 4, 6, 8, 10, 12, 15)) {
            replay.run(9148019, n);
            var status = replay.run(9148019, n + 1).getJSONObject("data");
            String topic = n < 6 ? "ptz" : n < 12 ? "preset" : "subscription.CATALOG";
            assertTrue(status.containsKey(topic), "missing device response for step " + n);
            replay.bind("prevSeq", status.getJSONObject(topic).getString("sequence"));
            if (n >= 12) replay.run(9148019, n + 2);
        }
        verify(loop.subscriptions).markInactive(DEVICE, SubscriptionConstant.Type.CATALOG);
        replay.verify(16, 5, 48);
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private AlarmController alarmStore(Gb28181ProtocolHandler ingress) {
        var rows = new HashMap<Long, AlarmDO>();
        var store = mock(AlarmService.class);
        when(store.save(any(AlarmDO.class))).thenAnswer(i -> {
            var alarm = i.getArgument(0, AlarmDO.class);
            alarm.setId(1L + rows.size());
            return rows.putIfAbsent(alarm.getId(), alarm) == null;
        });
        when(store.page(any(Page.class), any())).thenAnswer(i -> {
            var page = i.getArgument(0, Page.class);
            page.setTotal(rows.size());
            return page.setRecords(List.copyOf(rows.values()));
        });
        when(store.getById(anyLong())).thenAnswer(i -> {
            var copy = new AlarmDO();
            BeanUtils.copyProperties(rows.get(i.getArgument(0)), copy);
            return copy;
        });
        when(store.updateById(any(AlarmDO.class))).thenAnswer(i -> {
            var alarm = i.getArgument(0, AlarmDO.class);
            return rows.replace(alarm.getId(), alarm) != null;
        });
        var manager = new AlarmManager();
        setField(manager, "alarmService", store);
        setField(manager, "alarmAssembler", new AlarmAssembler());
        setField(ingress, "alarmManager", manager);
        var alarms = new AlarmController();
        setField(alarms, "alarmManager", manager);
        setField(alarms, "alarmWebAssembler", new AlarmWebAssembler());
        return alarms;
    }

    private static String time(Object millis) {
        return Instant.ofEpochMilli(assertInstanceOf(Long.class, millis)).atZone(java.time.ZoneOffset.UTC).toLocalDateTime()
            .format(java.time.format.DateTimeFormatter.ISO_LOCAL_DATE_TIME);
    }

    void alarmsConfigGuardAndRecordQuery() throws Exception {
        var loop = new DeviceLoop();
        var cmdApi = new DeviceCmdController();
        setField(cmdApi, "gbCommandService", loop.service);
        loop.wire("alarmCommand", new VoglanderServerAlarmCommand());
        loop.wire("configCommand", new VoglanderServerConfigCommand());
        loop.wire("guardCommand", new VoglanderServerGuardCommand());
        loop.wire("recordCommand", new VoglanderServerRecordCommand());
        var ingress = new Gb28181ProtocolHandler();
        setField(ingress, "eventPublisher", loop.events);
        setField(ingress, "subscriptionManager", loop.subscriptions);
        setField(ingress, "deviceManager", loop.devices);
        doAnswer(i -> {
            Consumer<DeviceDTO.ExtendInfo> update = i.getArgument(1);
            update.accept(loop.row.getExtendInfo());
            return null;
        }).when(loop.devices).patchExtendInfo(eq(DEVICE), any());
        var queries = new LabQueryListener(loop.events, client, channels);
        var config = new LabConfigListener(loop.events, commands);
        var replay = replay(controller, cmdApi, loop.reads, alarmStore(ingress));

        loop.route(Gb28181CommandType.QUERY_ALARM.type(), cmd -> {
            var payload = new JSONObject(cmd.payload());
            var request = new DeviceAlarmQuery("Alarm", "1", cmd.deviceId());
            request.setStartTime(time(payload.get("startTime")));
            request.setEndTime(time(payload.get("endTime")));
            request.setStartAlarmPriority(payload.getString("startPriority"));
            request.setEndAlarmPriority(payload.getString("endPriority"));
            request.setAlarmType(payload.getString("alarmType"));
            request.setAlarmMethod(payload.getString("alarmMethod"));
            var notification = queries.onAlarmQuery(loop.platform, request);
            ingress.handle(new DeviceEvent(ingress.protocol(), "Notify", "Alarm", notification.getDeviceId(),
                notification.getSn(), 1, JSON.parseObject(JSON.toJSONString(notification)), "mock-node"));
            return notification.getSn();
        });
        loop.route(Gb28181CommandType.CONTROL_ALARM_RESET.type(), cmd -> {
            var reset = new DeviceControlAlarm("DeviceControl", "2", cmd.deviceId());
            reset.setAlarmCmd("ResetAlarm");
            reset.setAlarmInfo(new JSONObject(cmd.payload()).to(DeviceControlAlarm.AlarmInfo.class));
            loop.control.onAlarmReset(loop.platform, reset);
            return reset.getSn();
        });
        loop.route(Gb28181CommandType.CONFIG_DOWNLOAD.type(), cmd -> {
            var request = new DeviceConfigDownload("ConfigDownload", "3", cmd.deviceId());
            request.setConfigType((String) cmd.payload().get("configType"));
            var response = queries.onConfigDownloadQuery(loop.platform, request);
            ingress.handle(new DeviceEvent(ingress.protocol(), "Response", "Config", response.getDeviceId(),
                response.getSn(), 1, JSON.parseObject(JSON.toJSONString(response)), "mock-node"));
            return response.getSn();
        });
        loop.route(Gb28181CommandType.CONFIG_BASIC_PARAM.type(), cmd -> {
            var request = new DeviceConfigControl("DeviceConfig", "4", cmd.deviceId());
            request.setBasicParam(new JSONObject(cmd.payload()).to(DeviceConfigControl.BasicParam.class));
            config.onBasicParamConfig(loop.platform, request);
            return request.getSn();
        });
        loop.route(Gb28181CommandType.CONTROL_GUARD.type(), cmd -> {
            var guard = new DeviceControlGuard("DeviceControl", "5", cmd.deviceId());
            guard.setGuardCmd((String) cmd.payload().get("guardCmd"));
            loop.control.onGuard(loop.platform, guard);
            return guard.getSn();
        });
        loop.route(Gb28181CommandType.QUERY_RECORD_INFO.type(), cmd -> {
            var request = new DeviceRecordQuery("RecordInfo", "6", cmd.deviceId());
            request.setStartTime(time(cmd.payload().get("startTime")));
            request.setEndTime(time(cmd.payload().get("endTime")));
            var response = queries.onRecordInfoQuery(loop.platform, request);
            assertEquals(1, response.getSumNum());
            assertEquals(request.getStartTime(), response.getRecordList().get(0).getStartTime());
            return response.getSn();
        });
        for (int n = 2; n <= 17; n++) {
            var result = replay.run(9148018, n);
            if (n == 4) {
                var row = result.getJSONObject("data").getJSONArray("items").getJSONObject(0);
                replay.bind("gbAlarm", row.getString("id"));
            }
            String kind = switch (n) {
                case 8 -> "alarmreset";
                case 12 -> "config";
                case 14, 16 -> "guard";
                default -> null;
            };
            if (kind != null) {
                var entry = result.getJSONObject("data").getJSONObject(kind);
                assertNotNull(entry, kind);
                replay.bind("prevSeq", entry.getString("sequence"));
            }
        }
        verify(loop.registry).require(Gb28181CommandType.QUERY_RECORD_INFO.type());
        replay.verify(16, 11, 48);
    }
}
