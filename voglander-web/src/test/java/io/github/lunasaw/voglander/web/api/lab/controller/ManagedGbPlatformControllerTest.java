package io.github.lunasaw.voglander.web.api.lab.controller;

import io.github.lunasaw.voglander.client.service.device.Gb28181DeviceCommandService;
import io.github.lunasaw.voglander.common.event.SseRelayEvent;
import io.github.lunasaw.voglander.intergration.wrapper.gb28181.config.properties.VoglanderSipClientProperties;
import io.github.lunasaw.voglander.intergration.wrapper.gb28181.lab.LabChannelHolder;
import io.github.lunasaw.voglander.intergration.wrapper.gb28181.lab.LabMediaPushService;
import io.github.lunasaw.voglander.service.live.MediaPlayService;
import io.github.lunasaw.voglander.service.live.dto.LivePlayDTO;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.web.server.ResponseStatusException;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class ManagedGbPlatformControllerTest {
    static final String ID="34020000001320000011";
    static final String CHANNEL="34020000001320000001";
    static final String STREAM="gb_live_"+ID+"_"+CHANNEL;
    final Gb28181DeviceCommandService commands=mock(Gb28181DeviceCommandService.class);
    final MediaPlayService media=mock(MediaPlayService.class);
    final LabMediaPushService push=mock(LabMediaPushService.class);
    final ManagedGbPlatformController controller=newController();

    private ManagedGbPlatformController newController() {
        var client=mock(VoglanderSipClientProperties.class);
        when(client.getClientId()).thenReturn(ID);
        return new ManagedGbPlatformController(commands,media,client,new LabChannelHolder(),push);
    }
    @Test void actionsStayFixedAndPlaybackDoesNotExposeUpstream() {
        assertEquals(400,assertThrows(ResponseStatusException.class,()->action("http://example.invalid")).getStatusCode().value());
        assertEquals(400,assertThrows(ResponseStatusException.class,()->controller.command(Map.of("action","CATALOG","deviceId","other"))).getStatusCode().value());
        assertEquals(404,assertThrows(ResponseStatusException.class,controller::flv).getStatusCode().value());
        var started=new LivePlayDTO();
        started.setStreamId(STREAM);
        when(media.startLive(any())).thenReturn(started);
        action("PLAY"); action("PLAY");
        verify(media).startLive(argThat(dto->ID.equals(dto.getDeviceId())&&CHANNEL.equals(dto.getChannelId())));
        assertEquals("video/x-flv", controller.flv().getHeaders().getContentType().toString());
        action("STOP");
        verify(media).closeStream(STREAM);
        verify(push).stop();
        assertEquals(404,assertThrows(ResponseStatusException.class,controller::flv).getStatusCode().value());
    }
    @Test void timelineUsesOnlyRealScopedEventsAndRetainsBoundedReplay() {
        controller.observed(new SseRelayEvent("device.register",Map.of("deviceId","other-device")));
        controller.observed(new SseRelayEvent("clientcmd.ptz",Map.of("deviceId",CHANNEL,"moving",true,"password","ignored")));
        var first=controller.timeline(0).getBody().getData().items().get(0);
        assertEquals("PLATFORM_TO_DEVICE",first.direction());
        assertEquals(Map.of("moving",true),first.fields());
        for(int i=0;i<260;i++) controller.observed(new SseRelayEvent("device.register",
            Map.of("deviceId",ID,"expire",3600,"remoteIp","127.0.0.1")));
        var page=controller.timeline(first.seq()).getBody().getData();
        assertTrue(page.reset());
        assertEquals(128,page.items().size());
        assertEquals(6,page.items().get(0).seq());
        assertEquals("DEVICE_TO_PLATFORM",page.items().get(0).direction());
    }
    private void action(String name) {controller.command(Map.of("action",name));}
}
