package io.github.lunasaw.voglander.web.api.lab.controller;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import io.github.lunasaw.voglander.intergration.wrapper.gb28181.config.properties.VoglanderSipClientProperties;
import io.github.lunasaw.voglander.intergration.wrapper.gb28181.config.properties.VoglanderSipServerProperties;
import io.github.lunasaw.voglander.intergration.wrapper.gb28181.lab.LabChannelHolder;
import io.github.lunasaw.voglander.intergration.wrapper.gb28181.lab.LabKeepaliveScheduler;
import io.github.lunasaw.voglander.intergration.wrapper.gb28181.lab.LabMediaPushService;
import io.github.lunasaw.voglander.intergration.wrapper.gb28181.lab.LabMediaPushService.PushStatus;
import io.github.lunasaw.voglander.intergration.wrapper.gb28181.lab.LabSessionHolder;
import io.github.lunasaw.voglander.intergration.wrapper.gb28181.lab.LabSipClient;
import io.github.lunasaw.voglander.web.api.lab.domain.LabCatalogPushReq;
import io.github.lunasaw.voglander.web.api.lab.domain.LabRegisterReq;
import io.github.lunasaw.voglander.web.exception.GlobalExceptionHandler;

/**
 * LabClientController 单元测试（纯 Mockito，业务层禁 @SpringBootTest）：
 * register 带参→holder.apply、不带→reset；unregister→reset；catalog/push→channelHolder.update。
 */
@ExtendWith(MockitoExtension.class)
class LabClientControllerTest {

    @Mock LabSipClient                 labSipClient;
    @Mock LabKeepaliveScheduler        labKeepaliveScheduler;
    @Mock LabSessionHolder             labSessionHolder;
    @Mock LabChannelHolder             labChannelHolder;
    @Mock LabMediaPushService          labMediaPushService;
    @Mock io.github.lunasaw.voglander.intergration.wrapper.gb28181.lab.LabPushProperties   pushProps;
    @Mock VoglanderSipClientProperties clientProps;
    @Mock VoglanderSipServerProperties serverProps;

    @InjectMocks LabClientController controller;

    @Test
    @DisplayName("register 带目标覆盖 → holder.apply 携带快照，并 register(expires)")
    void register_withOverride_applies() {
        LabRegisterReq req = new LabRegisterReq();
        req.setExpires(1800);
        req.setServerId("44010000002000000001");
        req.setServerIp("10.0.0.9");
        req.setServerPort(15060);
        req.setTransport("TCP");

        controller.register(req);

        ArgumentCaptor<LabSessionHolder.Snapshot> captor = ArgumentCaptor.forClass(LabSessionHolder.Snapshot.class);
        verify(labSessionHolder).apply(captor.capture());
        verify(labSessionHolder, never()).reset();
        LabSessionHolder.Snapshot s = captor.getValue();
        org.assertj.core.api.Assertions.assertThat(s.getServerId()).isEqualTo("44010000002000000001");
        org.assertj.core.api.Assertions.assertThat(s.getServerPort()).isEqualTo(15060);
        org.assertj.core.api.Assertions.assertThat(s.getTransport()).isEqualTo("TCP");
        verify(labSipClient).register(1800);
    }

    @Test
    @DisplayName("register 不带参数 → holder.reset（自环），register(3600 默认)")
    void register_noOverride_resets() {
        controller.register(new LabRegisterReq());   // 全默认，无覆盖

        verify(labSessionHolder).reset();
        verify(labSessionHolder, never()).apply(any());
        verify(labSipClient).register(3600);
    }

    @Test
    @DisplayName("register(null) → reset + 默认 3600")
    void register_nullReq_resets() {
        controller.register(null);
        verify(labSessionHolder).reset();
        verify(labSipClient).register(3600);
    }

    @Test
    @DisplayName("unregister → register(0) + holder.reset")
    void unregister_resets() {
        controller.unregister();
        verify(labSipClient).register(0);
        verify(labSessionHolder).reset();
    }

    @Test
    @DisplayName("catalog/push 带参 → channelHolder.update + pushCatalog")
    void pushCatalog_withReq() {
        LabCatalogPushReq req = new LabCatalogPushReq();
        req.setChannelCount(8);
        req.setCatalogName("Cam");

        controller.pushCatalog(req);

        verify(labChannelHolder).update(8, "Cam");
        verify(labSipClient).pushCatalog(8, "Cam");
    }

    @Test
    @DisplayName("catalog/push 无 body → 默认 4/Lab-ch")
    void pushCatalog_nullReq_default() {
        controller.pushCatalog(null);
        verify(labChannelHolder).update(LabChannelHolder.DEFAULT_COUNT, LabChannelHolder.DEFAULT_NAME_PREFIX);
        verify(labSipClient).pushCatalog(LabChannelHolder.DEFAULT_COUNT, LabChannelHolder.DEFAULT_NAME_PREFIX);
    }

    @Test
    @DisplayName("catalog/push catalogName 空白 → 回落 Lab-ch 默认前缀")
    void pushCatalog_blankName_default() {
        LabCatalogPushReq req = new LabCatalogPushReq();
        req.setChannelCount(2);
        req.setCatalogName("   ");

        controller.pushCatalog(req);

        verify(labChannelHolder).update(eq(2), eq(LabChannelHolder.DEFAULT_NAME_PREFIX));
    }

    @Test
    @DisplayName("push/start 透传 ffmpegPath/mediaFile，目标用最近 INVITE 缓存(null)")
    void pushStart_passesOverrides() {
        io.github.lunasaw.voglander.web.api.lab.domain.LabPushStartReq req =
            new io.github.lunasaw.voglander.web.api.lab.domain.LabPushStartReq();
        req.setFfmpegPath("/opt/ffmpeg");
        req.setMediaFile("/data/v.mp4");

        controller.pushStart(req);

        verify(labMediaPushService).startPush(eq(null), eq("/opt/ffmpeg"), eq("/data/v.mp4"), eq(null));
    }

    @Test
    @DisplayName("push/start 无 body → 全用配置默认值（三参均 null）")
    void pushStart_nullReq() {
        controller.pushStart(null);
        verify(labMediaPushService).startPush(eq(null), eq(null), eq(null), eq(null));
    }

    @Test
    void pushStart_missingInviteReturnsFixedHint() throws Exception {
        var service = new LabMediaPushService(pushProps, clientProps, mock(ApplicationEventPublisher.class));
        ReflectionTestUtils.setField(controller, "labMediaPushService", service);
        checkPushError("无 INVITE 目标，请先在平台端发起实时点播");
    }

    @Test
    void pushStart_unknownStateKeepsGenericMessage() throws Exception {
        when(labMediaPushService.startPush(null, null, null, null))
            .thenThrow(new IllegalStateException("无 INVITE 目标，内部诊断信息"));
        checkPushError("系统异常，请稍后重试");
    }

    private void checkPushError(String message) throws Exception {
        MockMvcBuilders.standaloneSetup(controller).setControllerAdvice(new GlobalExceptionHandler()).build()
            .perform(post("/api/v1/lab/client/push/start"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.code").value(500))
            .andExpect(jsonPath("$.msg").value(message))
            .andExpect(jsonPath("$.data").doesNotHaveJsonPath());
    }

    @Test
    @DisplayName("push/stop → 调 service.stop")
    void pushStop_callsStop() {
        controller.pushStop();
        verify(labMediaPushService).stop();
    }

    @Test
    @DisplayName("push/status → 调 service.status")
    void pushStatus_callsStatus() {
        var idle = PushStatus.idle();
        when(labMediaPushService.status()).thenReturn(idle);

        assertEquals(idle, controller.pushStatus().getData());
        assertNull(idle.getCallId());
        assertNull(idle.getMediaIp());
        assertNull(idle.getSsrc());
        assertNull(idle.getCmd());
        assertNull(idle.getLastLog());
        verify(labMediaPushService).status();
    }

    @Test
    void pushDetailsAreOmittedOnlyInManagedMode() {
        var running = new PushStatus();
        running.setState("RUNNING");
        running.setStartMs(100L);
        running.setCallId("synthetic");
        running.setMediaIp("127.0.0.1");
        running.setSsrc("synthetic");
        running.setCmd("synthetic");
        running.setLastLog("started");
        when(labMediaPushService.status()).thenReturn(running);

        assertEquals(running, controller.pushStatus().getData());
        ReflectionTestUtils.setField(controller, "managedLocal", true);
        assertEquals(new LabClientController.ManagedPushState("RUNNING", 100L), controller.pushStatus().getData());
    }
}
