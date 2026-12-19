package io.github.lunasaw.voglander.web.api.device.vo;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Getter;
import lombok.RequiredArgsConstructor;

@Getter
@RequiredArgsConstructor
public class DeviceExportVO {
    @Schema(description = "查询进度和下载文件使用的业务任务 ID")
    private final String taskId;
}
