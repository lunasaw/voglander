package io.github.lunasaw.voglander.web.api.device;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Collections;

import io.github.lunasaw.voglander.common.constant.ApiConstant;
import io.github.lunasaw.voglander.common.domain.AjaxResult;
import io.github.lunasaw.voglander.service.export.DeviceExportService;
import io.github.lunasaw.voglander.web.api.auth.AuthenticatedUserResolver;
import io.github.lunasaw.voglander.web.api.device.vo.DeviceExportVO;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping(ApiConstant.API_INDEX_V1 + "/device-exports")
@Tag(name = "设备清单导出", description = "仅启用的站点管理员本人，须有有效角色的 Device:Device:Query 授权")
@RequiredArgsConstructor
public class DeviceExportController {
    private final AuthenticatedUserResolver users;
    private final DeviceExportService exports;

    @PostMapping
    @Operation(summary = "提交一次设备清单导出", description = "无正文或筛选参数。同键返回原任务。非法参数 400，"
        + "未登录 401，无权限 403，幂等冲突 409，默认关闭或任务执行器不可用 503。")
    public AjaxResult<DeviceExportVO> submit(
        @RequestHeader("Authorization") String authorization,
        @Parameter(description = "1–128 个可见 ASCII 字符，不含空格", required = true)
        @RequestHeader("Idempotency-Key") String key, HttpServletRequest request)
        throws IOException {
        var actor = users.resolveBearer(authorization);
        boolean unsupported = !request.getParameterMap().isEmpty()
            || Collections.list(request.getHeaders("Idempotency-Key")).size() != 1
            || request.getContentLengthLong() > 0 || request.getInputStream().read() != -1;
        return AjaxResult.success(new DeviceExportVO(exports.submit(actor, key, unsupported)));
    }

    @GetMapping("/{taskId}/file")
    @Operation(summary = "下载本人设备清单", description = "成功返回 UTF-8 CSV。未登录 401，无权限 403，"
        + "无件或过期 404，处理中 409，功能关闭或存储故障 503。")
    public ResponseEntity<byte[]> download(@RequestHeader("Authorization") String authorization,
        @Parameter(description = "创建接口返回的业务任务 ID") @PathVariable String taskId) {
        byte[] csv = exports.download(users.resolveBearer(authorization), taskId);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
            .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"devices.csv\"")
            .contentType(new MediaType("text", "csv", StandardCharsets.UTF_8))
            .contentLength(csv.length).body(csv);
    }
}
