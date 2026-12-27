package io.github.lunasaw.voglander.web.api.event.assembler;

import java.util.List;

import org.springframework.stereotype.Component;

import io.github.lunasaw.voglander.client.domain.event.DeviceEventDTO;
import io.github.lunasaw.voglander.client.domain.event.DeviceEventPageDTO;
import io.github.lunasaw.voglander.service.event.DeviceEventQueryService.DeviceEventTypeInfo;
import io.github.lunasaw.voglander.web.api.event.vo.DeviceEventPageVO;
import io.github.lunasaw.voglander.web.api.event.vo.DeviceEventTypeVO;
import io.github.lunasaw.voglander.web.api.event.vo.DeviceEventTypesVO;
import io.github.lunasaw.voglander.web.api.event.vo.DeviceEventVO;

/**
 * Web-layer assembler mapping Device Perception Event V1.0 DTOs to wire VOs.
 */
@Component
public class DeviceEventWebAssembler {

    public DeviceEventVO toVO(DeviceEventDTO dto) {
        if (dto == null) {
            return null;
        }
        return new DeviceEventVO(
            dto.eventId(),
            dto.eventType(),
            dto.eventName(),
            dto.eventMode(),
            dto.status(),
            dto.revision(),
            dto.sourceType(),
            dto.protocol(),
            dto.deviceId(),
            dto.channelId(),
            dto.deviceName(),
            dto.channelName(),
            dto.sourceKey(),
            dto.originalType(),
            dto.occurredTime(),
            dto.timeSource(),
            dto.receivedTime(),
            dto.updatedTime(),
            dto.lastObservedTime(),
            dto.endedTime(),
            dto.durationMs(),
            dto.description(),
            dto.sourceLevel()
        );
    }

    public DeviceEventPageVO toPageVO(DeviceEventPageDTO page) {
        List<DeviceEventVO> items = page.items().stream().map(this::toVO).toList();
        return new DeviceEventPageVO(items, page.total(), page.page(), page.size());
    }

    public DeviceEventTypesVO toTypesVO(List<DeviceEventTypeInfo> types) {
        List<DeviceEventTypeVO> items = types.stream()
            .map(info -> new DeviceEventTypeVO(info.eventType(), info.eventName(), List.copyOf(info.modes())))
            .toList();
        return new DeviceEventTypesVO(items);
    }
}
