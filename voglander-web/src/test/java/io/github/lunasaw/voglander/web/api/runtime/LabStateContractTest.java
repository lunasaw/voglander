package io.github.lunasaw.voglander.web.api.runtime;

import com.fasterxml.jackson.databind.node.BooleanNode;
import com.luna.common.dto.ResultDTOUtils;
import io.github.lunasaw.voglander.client.service.device.Gb28181DeviceCommandService;
import io.github.lunasaw.voglander.common.event.SseRelayEvent;
import io.github.lunasaw.voglander.intergration.wrapper.gb28181.config.properties.VoglanderSipClientProperties;
import io.github.lunasaw.voglander.intergration.wrapper.gb28181.lab.LabChannelHolder;
import io.github.lunasaw.voglander.intergration.wrapper.gb28181.lab.LabKeepaliveScheduler;
import io.github.lunasaw.voglander.intergration.wrapper.gb28181.lab.LabMediaPushService;
import io.github.lunasaw.voglander.intergration.wrapper.gb28181.lab.LabPushProperties;
import io.github.lunasaw.voglander.intergration.wrapper.gb28181.lab.LabSessionHolder;
import io.github.lunasaw.voglander.intergration.wrapper.gb28181.lab.LabSipClient;
import io.github.lunasaw.voglander.manager.manager.RuntimeSettingsManager;
import io.github.lunasaw.voglander.service.live.MediaPlayService;
import io.github.lunasaw.voglander.service.live.dto.LivePlayDTO;
import io.github.lunasaw.voglander.web.api.lab.controller.LabClientController;
import io.github.lunasaw.voglander.web.api.lab.controller.ManagedGbPlatformController;
import io.github.lunasaw.voglander.web.config.ProtocolLabRuntimeSettings;
import java.io.ByteArrayInputStream;
import java.net.HttpURLConnection;
import java.net.Proxy;
import java.net.URI;
import java.net.URL;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.springframework.beans.BeanUtils;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.http.MediaType;
import org.springframework.test.json.JsonCompareMode;
import org.springframework.test.util.ReflectionTestUtils;

import static io.github.lunasaw.voglander.manager.manager.RuntimeSettingsManager.Definition.PROTOCOL_LAB_ENABLED;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.util.ReflectionTestUtils.setField;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class LabStateContractTest {
    private static final String DEVICE = "34020000001320000011";
    private final VoglanderSipClientProperties client = mock(VoglanderSipClientProperties.class);
    private final LabChannelHolder channels = new LabChannelHolder();
    private final LabMediaPushService push = new LabMediaPushService(new LabPushProperties(), client,
        mock(ApplicationEventPublisher.class));
    private final RuntimeSettingsManager runtime = mock(RuntimeSettingsManager.class);
    private final AtomicReference<RuntimeSettingsManager.Value> state =
        new AtomicReference<>(new RuntimeSettingsManager.Value(true, 1, Instant.EPOCH));
    private ProtocolLabRuntimeSettings settings;

    private StateContract setup(Object controller) throws Exception {
        var auth = StateContract.auth();
        var providers = new StaticListableBeanFactory();
        when(runtime.read(PROTOCOL_LAB_ENABLED)).thenAnswer(i -> Optional.of(state.get()));
        when(runtime.compareAndSet(eq(PROTOCOL_LAB_ENABLED), anyBoolean(), anyLong())).thenAnswer(i -> {
            long version = i.getArgument(2);
            if (state.get().version() != version) return Optional.empty();
            state.set(new RuntimeSettingsManager.Value(i.getArgument(1), version + 1, Instant.EPOCH));
            return Optional.of(state.get());
        });
        settings = new ProtocolLabRuntimeSettings(auth, providers.getBeanProvider(LabMediaPushService.class),
            providers.getBeanProvider(LabKeepaliveScheduler.class), providers.getBeanProvider(LabSipClient.class),
            true, "target/mock-lab", runtime);
        return StateContract.lab(controller, settings, auth);
    }

    @Test
    void labDispatchesAndKeepsPushIdleWithoutAnInvite() throws Exception {
        var sip = mock(LabSipClient.class);
        var timer = mock(ScheduledExecutorService.class);
        var scheduled = mock(ScheduledFuture.class);
        doReturn(scheduled).when(timer).scheduleWithFixedDelay(any(), eq(0L), eq(30L), eq(TimeUnit.SECONDS));
        var keepalive = BeanUtils.instantiateClass(LabKeepaliveScheduler.class
            .getDeclaredConstructor(LabSipClient.class, ScheduledExecutorService.class), sip, timer);
        var identities = new LabSessionHolder();
        var controller = new LabClientController();
        setField(controller, "labSipClient", sip);
        setField(controller, "labChannelHolder", channels);
        setField(controller, "labKeepaliveScheduler", keepalive);
        setField(controller, "labSessionHolder", identities);
        setField(controller, "labMediaPushService", push);
        var http = setup(controller);
        var order = inOrder(sip, timer, scheduled);
        emptySuccess(http, 3);
        order.verify(sip).register(300);
        assertNull(identities.current());
        emptySuccess(http, 4);
        order.verify(sip).keepalive();
        var enabled = http.call("lab-5").required("data");
        assertTrue(enabled.required("enabled").booleanValue());
        assertEquals(30, enabled.required("intervalSec").numberValue());
        order.verify(timer).scheduleWithFixedDelay(any(), eq(0L), eq(30L), eq(TimeUnit.SECONDS));
        var disabled = http.call("lab-6").required("data");
        assertEquals(BooleanNode.FALSE, disabled.required("enabled"));
        assertEquals(0, disabled.required("intervalSec").numberValue());
        order.verify(scheduled).cancel(false);
        emptySuccess(http, 7);
        assertEquals(1, channels.current().getCount());
        order.verify(sip).pushCatalog(1, LabChannelHolder.DEFAULT_NAME_PREFIX);
        emptySuccess(http, 8);
        order.verify(sip).pushDeviceInfo("Voglander", "LabDevice", "v1.0.6");
        emptySuccess(http, 9);
        order.verify(sip).pushAlarm(1, 1, null);
        var initial = http.call("lab-11").required("data");
        assertTrue(initial.isObject());
        assertEquals(initial, http.call("lab-12").required("data"));
        assertEquals(initial, http.call("lab-11").required("data"));
        assertEquals("无 INVITE 目标，请先在平台端发起实时点播", http.call("lab-13").required("msg").textValue());
        assertEquals("IDLE", http.call("lab-14").at("/data/state").textValue());
        assertEquals("IDLE", http.call("lab-15").at("/data/state").textValue());
        assertEquals("IDLE", http.call("lab-14").at("/data/state").textValue());
        emptySuccess(http, 16);
        order.verify(sip).register(0);
        assertNull(identities.current());
        verifyNoMoreInteractions(sip, timer, scheduled);
        http.order("lab", 3, 4, 5, 6, 7, 8, 9, 11, 12, 11, 13, 14, 15, 14, 16);
    }

    private static void emptySuccess(StateContract http, int step) throws Exception {
        var response = http.call("lab-" + step);
        assertEquals("操作成功", response.required("msg").textValue());
        assertFalse(response.has("data"));
    }

    @Test
    void sharedCatalogRejectsFailedDispatchThenAcceptsRetry() throws Exception {
        when(client.getClientId()).thenReturn(DEVICE);
        var commands = mock(Gb28181DeviceCommandService.class);
        var media = mock(MediaPlayService.class);
        var mvc = setup(new ManagedGbPlatformController(commands, media, client, channels, push)).mvc();
        var path = "/api/v1/lab/client/platform/command";
        var body = SharedApifox.enumRequest(547579764, "action", "CATALOG");
        var rejected = SharedApifox.response("pair:gb:reject", "POST", path);
        var accepted = SharedApifox.response("preview:547579764", "POST", path);
        assertEquals(409, rejected.status());
        assertEquals(202, accepted.status());
        // A 202 with accepted=false is a frontend fault injection, never a controller expectation.
        var fault = assertThrows(AssertionError.class,
            () -> SharedApifox.response("pair:gb:negativeFlag", "POST", path));
        assertTrue(fault.getMessage().contains("Replay-only Mock"));

        mvc.perform(post(path).servletPath(path).contentType(MediaType.APPLICATION_JSON).content(body))
            .andExpect(status().isForbidden());
        verifyNoInteractions(commands, media);

        when(commands.queryCatalog(DEVICE)).thenReturn(ResultDTOUtils.failure(500, "未发送", null))
            .thenReturn(ResultDTOUtils.success(null));
        int attempts = 0;
        for (var expected : List.of(rejected, accepted)) {
            mvc.perform(post(path).servletPath(path).header("Authorization", "Bearer qaToken")
                    .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().is(expected.status()))
                .andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                .andExpect(content().json(expected.body(), JsonCompareMode.STRICT));
            attempts++;
            verify(commands, times(attempts)).queryCatalog(DEVICE);
        }
        verifyNoMoreInteractions(commands, media);
    }

    @Test
    void managedLabGuardsTimelinePlayStreamAndShutdown() throws Exception {
        when(client.getClientId()).thenReturn(DEVICE);
        var media = mock(MediaPlayService.class);
        var commands = mock(Gb28181DeviceCommandService.class);
        var controller = new ManagedGbPlatformController(commands, media, client, channels, push);
        var http = setup(controller);
        setField(settings, "managed", controller);
        String channel = channels.channelIdOf(DEVICE, 1);
        String stream = "gb_live_" + DEVICE + "_" + channel;
        var play = new LivePlayDTO();
        play.setStreamId(stream);
        when(media.startLive(argThat(s -> DEVICE.equals(s.getDeviceId()) && channel.equals(s.getChannelId())))).thenReturn(play);

        // Block outbound I/O even on the MVC async thread. Exercise the production FLV body writer.
        var source = mock(URI.class);
        var url = mock(URL.class);
        var peer = mock(HttpURLConnection.class);
        byte[] bytes = {'F', 'L', 'V', 1, 1, 0, 0, 0, 9, 0, 0, 0, 0};
        when(source.toURL()).thenReturn(url);
        when(url.openConnection(Proxy.NO_PROXY)).thenReturn(peer);
        when(peer.getResponseCode()).thenReturn(200);
        when(peer.getInputStream()).thenReturn(new ByteArrayInputStream(bytes));
        setField(controller, "loopbackFlv", source);

        for (int n = 1; n <= 8; n++) http.call("managed-" + n);
        verifyNoInteractions(media, commands, peer);
        var initial = http.call("managed-9").required("data");
        assertEquals(0, initial.required("nextAfter").numberValue());
        assertTrue(initial.required("items").isArray() && initial.get("items").isEmpty());
        ReflectionTestUtils.invokeMethod(controller, "observed",
            new SseRelayEvent("device.catalog", Map.of("deviceId", DEVICE, "count", 4, "unlisted", true)));
        var page = http.call("managed-10").required("data");
        assertEquals(1, page.required("nextAfter").numberValue());
        assertEquals(1, page.required("items").size());
        var entry = page.at("/items/0");
        assertEquals("device.catalog", entry.required("topic").textValue());
        assertEquals("DEVICE_TO_PLATFORM", entry.required("direction").textValue());
        assertEquals(1, entry.required("fields").size());
        assertEquals(4, entry.at("/fields/count").intValue());
        assertTrue(http.call("managed-11").at("/data/reset").booleanValue());
        assertTrue(http.call("managed-12").at("/data/accepted").booleanValue());
        verify(media).startLive(any());
        http.flv("managed-13", bytes);
        verify(media).keepAlive(stream);
        verify(peer).disconnect();
        assertTrue(http.call("managed-14").at("/data/accepted").booleanValue());
        verify(media).closeStream(stream);
        http.call("managed-15");
        settings.updateRuntime("Bearer qaToken", false, 1);
        for (int n = 16; n <= 18; n++) http.call("managed-" + n);
        verifyNoMoreInteractions(media, commands);
        settings.updateRuntime("Bearer qaToken", true, 2);
        var finalItems = http.call("managed-19").requiredAt("/data/items");
        assertTrue(finalItems.isArray() && finalItems.isEmpty());
        http.order("managed", 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15, 16, 17, 18, 19);
    }
}
