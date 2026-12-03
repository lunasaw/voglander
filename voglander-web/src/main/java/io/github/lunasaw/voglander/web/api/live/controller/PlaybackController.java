package io.github.lunasaw.voglander.web.api.live.controller;


import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.web.bind.annotation.*;

import com.luna.common.dto.ResultDTO;

import java.util.List;
import io.github.lunasaw.voglander.service.live.DeviceRecordingService;
import io.github.lunasaw.voglander.service.live.MediaPlayService;
import io.github.lunasaw.voglander.service.live.dto.LiveStartDTO;
import io.github.lunasaw.voglander.web.api.live.assembler.LiveWebAssembler;
import io.github.lunasaw.voglander.web.api.live.domain.LivePlayVO;
import io.github.lunasaw.voglander.client.service.device.DeviceCommandService;
import io.github.lunasaw.voglander.common.constant.ApiConstant;
import io.github.lunasaw.voglander.common.domain.AjaxResult;
import io.github.lunasaw.voglander.web.api.live.domain.PlaybackControlReq;
import io.github.lunasaw.voglander.web.api.live.domain.PlaybackStartReq;
import io.github.lunasaw.voglander.web.api.live.domain.RecordQueryReq;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import lombok.extern.slf4j.Slf4j;

@Slf4j
@RestController
@RequestMapping(ApiConstant.API_INDEX_V1 + "/playback")
@Tag(name = "录像回放")
public class PlaybackController {

    @Autowired private DeviceCommandService deviceCommandService;
    @Autowired private DeviceRecordingService recordings;
    @Autowired private MediaPlayService mediaPlay;
    @Autowired private LiveWebAssembler liveAssembler;

    @PostMapping({"/start", "/session"})
    public AjaxResult<LivePlayVO> session(@Valid @RequestBody PlaybackStartReq req) {
        LiveStartDTO dto = new LiveStartDTO();
        dto.setDeviceId(req.getDeviceId());
        dto.setChannelId(req.getChannelId());
        dto.setStreamMode(req.getStreamMode());
        return AjaxResult.success(liveAssembler.dtoToVo(mediaPlay.startPlayback(dto, req.getStartTime(), req.getEndTime())));
    }

    @PostMapping("/stop")
    public AjaxResult<Boolean> stop(@Valid @RequestBody io.github.lunasaw.voglander.web.api.live.domain.LiveStopReq req) {
        return AjaxResult.success(mediaPlay.stopLive(req.getStreamId()));
    }

    @PostMapping("/control")
    public AjaxResult<Boolean> control(@Valid @RequestBody PlaybackControlReq req) {
        // D4 L1（2026-06-05）：接通暂停/继续（PLAY_RESUME/PLAY_NOW），经 streamId 反查 deviceId 真实下发；
        // PLAY_RANGE(seek)/PLAY_SPEED(倍速) 由服务层显式返回不支持。不再占位 return true。
        ResultDTO<Void> r = deviceCommandService.controlPlayback(req.getStreamId(), req.getAction(), req.getParam());
        return r.isSuccess() ? AjaxResult.success(true) : AjaxResult.error(r.getMessage());
    }

    @PostMapping("/records")
    public AjaxResult<List<DeviceRecordingService.Recording>> queryRecords(@Valid @RequestBody RecordQueryReq req) {
        return AjaxResult.success(recordings.query(req.getDeviceId(), req.getChannelId(), req.getStartTime(), req.getEndTime()));
    }
}
