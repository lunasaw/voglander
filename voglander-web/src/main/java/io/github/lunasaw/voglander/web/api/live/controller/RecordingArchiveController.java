package io.github.lunasaw.voglander.web.api.live.controller;

import java.io.IOException;
import java.util.List;
import java.util.NoSuchElementException;

import io.github.lunasaw.voglander.common.domain.AjaxResult;
import io.github.lunasaw.voglander.manager.manager.RecordingArchiveManager.Segment;
import io.github.lunasaw.voglander.service.live.RecordingArchiveService;
import io.github.lunasaw.voglander.service.live.RecordingArchiveService.Window;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.ServletRequestBindingException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;

@RestController
@RequestMapping("/api/v1/recording-archives")
@ConditionalOnProperty(name = "voglander.recording-archives.enabled", havingValue = "true")
@Tag(name = "多节点录像归档", description = "启用的站点管理员，Bearer 和实时权限。时间窗按 Unix 毫秒左闭右开，最多 7 天。")
@RequiredArgsConstructor
@Slf4j
public class RecordingArchiveController {
    private final RecordingArchiveService archives;

    public record IndexReq(@NotBlank String nodeId, @NotBlank String deviceId, @NotBlank String channelId,
                           @NotNull Long from, @NotNull Long to) {}
    public record GrantReq(@NotBlank String nodeId, @NotBlank String deviceId, @NotBlank String channelId,
                           @NotBlank @Pattern(regexp = "[0-9a-f]{64}") String key) {}
    public record IndexVO(int indexed, boolean complete) {}
    public record GrantVO(String ticket, long expiresAt) {}
    public record SegmentVO(String key, String nodeId, String deviceId, String channelId,
                            long startedAt, long closedAt, long bytes) {
        static SegmentVO from(Segment segment) {
            return new SegmentVO(segment.key(), segment.nodeId(), segment.deviceId(), segment.channelId(),
                segment.startedAt(), segment.closedAt(), segment.bytes());
        }
    }
    public record GapVO(long from, long to) {}
    public record ListVO(List<SegmentVO> segments, boolean complete) {}
    public record TimelineVO(List<SegmentVO> segments, boolean complete, List<GapVO> gaps) {}

    @PostMapping("/index")
    @Operation(summary = "核对单个节点指定时间窗的已完成片段")
    public AjaxResult<IndexVO> index(@Valid @RequestBody IndexReq input) throws IOException {
        var result = archives.index(new Window(input.nodeId(), input.deviceId(), input.channelId(), input.from(), input.to()));
        return AjaxResult.success(new IndexVO(result.indexed(), result.complete()));
    }

    @GetMapping("/list")
    @Operation(summary = "按开始时间、节点和片段标识升序列出至多 201 条索引")
    public AjaxResult<ListVO> list(@RequestParam(required = false) String nodeId, @RequestParam String deviceId,
        @RequestParam String channelId, @RequestParam long from, @RequestParam long to,
        @RequestParam(required = false) String afterKey) throws IOException {
        var page = archives.search(new Window(nodeId, deviceId, channelId, from, to), afterKey, false);
        return AjaxResult.success(new ListVO(page.segments().stream().map(SegmentVO::from).toList(), page.complete()));
    }

    @GetMapping("/timeline")
    @Operation(summary = "合并录像覆盖区间，仅对完整第一页报告空档")
    public AjaxResult<TimelineVO> timeline(@RequestParam(required = false) String nodeId, @RequestParam String deviceId,
        @RequestParam String channelId, @RequestParam long from, @RequestParam long to,
        @RequestParam(required = false) String afterKey) throws IOException {
        var page = archives.search(new Window(nodeId, deviceId, channelId, from, to), afterKey, true);
        return AjaxResult.success(new TimelineVO(page.segments().stream().map(SegmentVO::from).toList(), page.complete(),
            page.gaps().stream().map(gap -> new GapVO(gap.from(), gap.to())).toList()));
    }

    @PostMapping("/grant")
    @Operation(summary = "对已核实的单个节点和片段签发 300 秒播放票据")
    public ResponseEntity<AjaxResult<GrantVO>> grant(@Valid @RequestBody GrantReq input) {
        var grant = archives.grant(input.nodeId(), input.deviceId(), input.channelId(), input.key());
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
            .body(AjaxResult.success(new GrantVO(grant.ticket(), grant.expiresAt())));
    }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<AjaxResult<Void>> reject(Exception failure) {
        if (failure instanceof SecurityException) return reject(403, "无权限执行此操作");
        if (failure instanceof NoSuchElementException) return reject(404, "录像节点或片段不可用");
        if (failure instanceof ServletRequestBindingException || failure instanceof MethodArgumentNotValidException
            || failure instanceof IllegalArgumentException || failure instanceof HttpMessageNotReadableException
            || failure instanceof MethodArgumentTypeMismatchException) return reject(400, "录像请求参数无效");
        log.warn("录像归档不可用，异常类型={}", failure.getClass().getSimpleName());
        return reject(503, "录像归档暂不可用");
    }

    private static ResponseEntity<AjaxResult<Void>> reject(int code, String message) {
        return ResponseEntity.status(code).cacheControl(CacheControl.noStore()).body(AjaxResult.error(code, message));
    }
}
