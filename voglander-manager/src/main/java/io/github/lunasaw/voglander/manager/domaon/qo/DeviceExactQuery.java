package io.github.lunasaw.voglander.manager.domaon.qo;

import io.github.lunasaw.voglander.manager.domaon.dto.DeviceDTO;
import lombok.Getter;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;

/** 设备按字段精确分页、计数的条件。仅 null 表示未指定，extend 保留原文。 */
@Getter
@RequiredArgsConstructor
public final class DeviceExactQuery {
    @NonNull
    private final DeviceDTO entity;
}
