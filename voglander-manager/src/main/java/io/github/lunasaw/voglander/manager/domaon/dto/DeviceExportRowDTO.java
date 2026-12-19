package io.github.lunasaw.voglander.manager.domaon.dto;

import lombok.Getter;
import lombok.RequiredArgsConstructor;

/** The cursor orders batches, it is never a CSV column. */
@Getter
@RequiredArgsConstructor
public class DeviceExportRowDTO {
    private final long cursor;
    private final String deviceId;
    private final String name;
    private final Integer type;
    private final Integer status;
}
