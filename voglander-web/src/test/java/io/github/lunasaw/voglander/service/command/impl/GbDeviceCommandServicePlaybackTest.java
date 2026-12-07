package io.github.lunasaw.voglander.service.command.impl;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.luna.common.dto.ResultDTO;
import java.util.concurrent.CompletableFuture;

import io.github.lunasaw.voglander.intergration.wrapper.gb28181.server.command.ArchiveInfoTransport;
import io.github.lunasaw.voglander.intergration.wrapper.gb28181.server.command.alarm.VoglanderServerAlarmCommand;
import io.github.lunasaw.voglander.intergration.wrapper.gb28181.server.command.config.VoglanderServerConfigCommand;
import io.github.lunasaw.voglander.intergration.wrapper.gb28181.server.command.device.VoglanderServerDeviceCommand;
import io.github.lunasaw.voglander.intergration.wrapper.gb28181.server.command.media.VoglanderServerMediaCommand;
import io.github.lunasaw.voglander.intergration.wrapper.gb28181.server.command.ptz.VoglanderServerPtzCommand;
import io.github.lunasaw.voglander.intergration.wrapper.gb28181.server.command.record.VoglanderServerRecordCommand;
import io.github.lunasaw.voglander.manager.domaon.dto.MediaSessionDTO;
import io.github.lunasaw.voglander.manager.manager.MediaSessionManager;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

/** Playback control must use the exact existing dialog and reflect the final peer status. */
@DisplayName("GB28181 回放控制")
@ExtendWith(MockitoExtension.class)
class GbDeviceCommandServicePlaybackTest {

    @Mock
    private VoglanderServerDeviceCommand deviceCommand;
    @Mock
    private VoglanderServerPtzCommand    ptzCommand;
    @Mock
    private VoglanderServerMediaCommand  mediaCommand;
    @Mock
    private ArchiveInfoTransport          archiveControl;
    @Mock
    private VoglanderServerConfigCommand configCommand;
    @Mock
    private VoglanderServerAlarmCommand  alarmCommand;
    @Mock
    private VoglanderServerRecordCommand recordCommand;
    @Mock
    private MediaSessionManager          mediaSessionManager;

    @InjectMocks
    private GbDeviceCommandService        service;

    private MediaSessionDTO session(String streamId, String deviceId) {
        MediaSessionDTO dto = new MediaSessionDTO();
        dto.setStreamId(streamId);
        dto.setDeviceId(deviceId);
        dto.setCallId("call-"+streamId);
        dto.setSessionType("PLAYBACK");
        return dto;
    }

    @Test
    @DisplayName("PLAY_NOW(继续) → 同 SIP Call-ID 发送")
    void controlPlayback_playNow_dispatches() {
        when(mediaSessionManager.getByStreamId("s1")).thenReturn(session("s1", "dev1"));
        when(archiveControl.send(eq("call-s1"), argThat(body -> body != null && body.startsWith("PLAY")), eq(7)))
            .thenReturn(CompletableFuture.completedFuture(200));

        ResultDTO<Void> r = service.controlPlayback("s1", "PLAY_NOW", null);

        assertTrue(r.isSuccess());
        verify(archiveControl).send(eq("call-s1"), argThat(body -> body != null && body.startsWith("PLAY")), eq(7));
    }

    @Test
    @DisplayName("PLAY_RESUME(暂停) → 同 SIP Call-ID 发送")
    void controlPlayback_playResume_dispatches() {
        when(mediaSessionManager.getByStreamId("s1")).thenReturn(session("s1", "dev1"));
        when(archiveControl.send(eq("call-s1"), argThat(body -> body != null && body.startsWith("PAUSE")), eq(7)))
            .thenReturn(CompletableFuture.completedFuture(200));

        ResultDTO<Void> r = service.controlPlayback("s1", "PLAY_RESUME", null);

        assertTrue(r.isSuccess());
        verify(archiveControl).send(eq("call-s1"), argThat(body -> body != null && body.startsWith("PAUSE")), eq(7));
    }

    @Test
    @DisplayName("会话不存在 → 返回失败，不下发")
    void controlPlayback_sessionNotFound_fails() {
        when(mediaSessionManager.getByStreamId("ghost")).thenReturn(null);

        ResultDTO<Void> r = service.controlPlayback("ghost", "PLAY_NOW", null);

        assertFalse(r.isSuccess());
        verify(archiveControl, never()).send(any(), any(), eq(7));
    }

    @Test
    void seekDispatchesValidatedLongOffset() {
        when(mediaSessionManager.getByStreamId("s1")).thenReturn(session("s1", "dev1"));
        when(archiveControl.send(eq("call-s1"), argThat(body -> body != null && body.contains("npt=100")), eq(7)))
            .thenReturn(CompletableFuture.completedFuture(200));
        assertTrue(service.controlPlayback("s1", "PLAY_RANGE", "100").isSuccess());
        verify(archiveControl).send(eq("call-s1"), argThat(body -> body != null && body.contains("npt=100")), eq(7));
    }

    @Test
    void speedDispatchesValidatedDouble() {
        when(mediaSessionManager.getByStreamId("s1")).thenReturn(session("s1", "dev1"));
        when(archiveControl.send(eq("call-s1"), argThat(body -> body != null && body.contains("Scale: 2")), eq(7)))
            .thenReturn(CompletableFuture.completedFuture(200));
        assertTrue(service.controlPlayback("s1", "PLAY_SPEED", "2.0").isSuccess());
        verify(archiveControl).send(eq("call-s1"), argThat(body -> body != null && body.contains("Scale: 2")), eq(7));
    }

    @Test
    void refusesInvalidTimingAndNonPlaybackSession() {
        assertFalse(service.controlPlayback("s1", "PLAY_RANGE", "-1").isSuccess());
        assertFalse(service.controlPlayback("s1", "PLAY_SPEED", "NaN").isSuccess());
        var live = session("s1", "dev1");
        live.setSessionType("PLAY");
        when(mediaSessionManager.getByStreamId("s1")).thenReturn(live);
        assertFalse(service.controlPlayback("s1", "PLAY_SPEED", "2").isSuccess());
        verify(archiveControl, never()).send(any(), any(), eq(7));
    }

    @Test
    @DisplayName("未知 action → 返回失败")
    void controlPlayback_unknownAction_fails() {
        ResultDTO<Void> r = service.controlPlayback("s1", "WARP_SPEED", null);

        assertFalse(r.isSuccess());
        verify(archiveControl, never()).send(any(), any(), eq(7));
    }
    @Test
    void nonSuccessPeerStatusDoesNotReportSuccess() {
        when(mediaSessionManager.getByStreamId("s1")).thenReturn(session("s1", "dev1"));
        when(archiveControl.send(eq("call-s1"), argThat(body -> body != null && body.startsWith("PLAY")), eq(7)))
            .thenReturn(CompletableFuture.completedFuture(488), CompletableFuture.completedFuture(504));
        assertFalse(service.controlPlayback("s1", "PLAY_NOW", null).isSuccess());
        assertFalse(service.controlPlayback("s1", "PLAY_NOW", null).isSuccess());
    }
}
