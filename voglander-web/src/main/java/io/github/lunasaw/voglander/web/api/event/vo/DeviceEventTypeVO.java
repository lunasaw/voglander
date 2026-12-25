package io.github.lunasaw.voglander.web.api.event.vo;

import java.util.List;

import com.fasterxml.jackson.annotation.JsonInclude;

/**
 * Event type item VO for {@code GET /api/v1/events/types}.
 */
@JsonInclude(JsonInclude.Include.ALWAYS)
public record DeviceEventTypeVO(
    String eventType,
    String eventName,
    List<String> modes
) {}
