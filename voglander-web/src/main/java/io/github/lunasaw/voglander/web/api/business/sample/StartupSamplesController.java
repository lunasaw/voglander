package io.github.lunasaw.voglander.web.api.business.sample;

import io.github.lunasaw.voglander.common.domain.AjaxResult;
import io.github.lunasaw.voglander.manager.service.AuthService;
import io.github.lunasaw.voglander.web.api.vision.VisionController;
import java.util.ArrayList;
import java.util.List;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/business-settings/startup-samples")
public class StartupSamplesController {
    private static final String SOURCE = "STARTUP_SAMPLE";
    private static final Samples SAMPLES = new Samples(1, SOURCE, List.of(
        new Example("sample-media-a", "MEDIA", "合成机位 A", "GB28181 通道", "示例：已配置",
            "展示设备和通道的关系。此行不是设备注册记录，不代表在线或可点播。"),
        new Example("sample-media-b", "MEDIA", "合成机位 B", "ONVIF 媒体配置", "示例：主码流 / 子码流",
            "展示同一机位的两个媒体配置。没有真实设备地址或凭据。"),
        new Example("sample-recording-a", "RECORDING", "合成机位 A · 示例录像", "设备录像", "09:00:00–09:01:00 UTC",
            "展示录像查询结果中的覆盖区间，不对应真实画面，也不会生成录像文件。"),
        new Example("sample-recording-b", "RECORDING", "合成机位 B · 示例录像", "平台录像", "09:05:00–09:06:00 UTC",
            "展示平台录制和设备自带录像的区别。"),
        new Example("sample-tianyan-a", "TIANYAN", "虚构目标 V-01", "事件时间轴", "观察 A → 观察 B",
            "展示从机位 A 到机位 B 的两条合成记录，不推断目标走过的实际路径。"),
        new Example("sample-tianyan-b", "TIANYAN", "广州 · 440100", "行政区筛选", "示例：两条事件",
            "展示按行政区组织事件，不计入真实告警或任务统计。"),
        new Example("sample-capture-a", "IMAGE_COLLECTION", "合成机位 A · 定时采集", "采集任务", "示例：每 60 秒",
            "展示需要选择机位、采集间隔和采集范围。本示例不运行采集任务。"),
        new Example("sample-capture-b", "IMAGE_COLLECTION", "合成机位 B · 单次采集", "采集记录", "示例：一帧",
            "展示采集结果记录所需信息，不生成真实采集记录。")
    ));

    private final AuthService auth;
    private final StartupHistoricalVisionSummary historical;

    public StartupSamplesController(AuthService auth) {
        this(auth, StartupHistoricalVisionSummary.disabled());
    }

    @Autowired
    public StartupSamplesController(AuthService auth, StartupHistoricalVisionSummary historical) {
        this.auth = auth;
        this.historical = historical;
    }

    @GetMapping
    public ResponseEntity<AjaxResult<Samples>> get(
        @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String token
    ) {
        if (!VisionController.canManage(auth, token)) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).cacheControl(CacheControl.noStore())
                .body(AjaxResult.error(HttpStatus.FORBIDDEN.value(), "仅站点管理员可查看启动示例"));
        }
        var extra = historical.rows();
        if (extra.isEmpty()) {
            return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(AjaxResult.success(SAMPLES));
        }
        var rows = new ArrayList<>(SAMPLES.items());
        rows.addAll(extra);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
            .body(AjaxResult.success(new Samples(SAMPLES.schemaVersion(), SAMPLES.source(), List.copyOf(rows))));
    }

    public record Samples(int schemaVersion, String source, List<Example> items) {}

    public record Example(String id, String category, String title, String type, String exampleValue, String note) {}
}
