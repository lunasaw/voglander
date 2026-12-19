package io.github.lunasaw.voglander.web.api.iptv;

import io.github.lunasaw.voglander.common.domain.AjaxResult;
import io.github.lunasaw.voglander.manager.manager.iptv.IptvSyncLogManager;
import io.github.lunasaw.voglander.service.iptv.IptvSyncService;
import io.github.lunasaw.voglander.web.api.iptv.assembler.IptvWebAssembler;
import io.github.lunasaw.voglander.web.api.iptv.vo.IptvVO;
import io.swagger.v3.oas.annotations.Operation;
import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/iptv/sync")
@RequiredArgsConstructor
@ConditionalOnProperty(name = "iptv.api.enable", havingValue = "true")
public class IptvSyncController extends IptvResponses {
    private final IptvSyncService sync;
    private final IptvSyncLogManager logs;

    @PostMapping("/trigger")
    @Operation(summary = "受理一次 IPTV 同步", description = "仅接受查询参数 mode，取值 full 或 incremental")
    public AjaxResult<IptvVO.Receipt> trigger(@RequestParam("mode") String mode, HttpServletRequest request) {
        if (request.getParameterMap().size() != 1 || request.getParameterValues("mode").length != 1
            || request.getContentLengthLong() > 0 || request.getHeader("Transfer-Encoding") != null) {
            return error("参数错误");
        }
        var result = sync.manual(IptvWebAssembler.mode(mode));
        return switch (result.status()) {
            case ACCEPTED -> ok(new IptvVO.Receipt(result.logId()));
            case BUSY -> error("同步任务正在执行中");
            case DISABLED -> error("同步任务未启用");
        };
    }

    @GetMapping("/log/page")
    @Operation(summary = "分页读取 IPTV 同步日志")
    public AjaxResult<IptvVO.Page<IptvVO.SyncLog>> page(
        @RequestParam(name = "page", defaultValue = "1") int page,
        @RequestParam(name = "size", defaultValue = "20") int size,
        @RequestParam(name = "status", required = false) String status) {
        if (size > 1000) {
            return error("单页最大 1000 条");
        }
        var rows = logs.page(status, page, size);
        return ok(new IptvVO.Page<>(rows.total(), rows.items().stream().map(IptvWebAssembler::log).toList()));
    }
}
