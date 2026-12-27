package io.github.lunasaw.voglander.web.api.event.vo;

import java.util.List;

import com.fasterxml.jackson.annotation.JsonInclude;

/**
 * Page response payload VO for {@code POST /api/v1/events/page}.
 */
@JsonInclude(JsonInclude.Include.ALWAYS)
public record DeviceEventPageVO(
    List<DeviceEventVO> items,
    long total,
    int page,
    int size
) {}
