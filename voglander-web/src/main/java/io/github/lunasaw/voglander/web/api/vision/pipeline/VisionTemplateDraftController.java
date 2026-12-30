package io.github.lunasaw.voglander.web.api.vision.pipeline;

import java.math.BigDecimal;
import java.util.List;

import com.alibaba.fastjson2.JSONObject;
import io.github.lunasaw.voglander.common.domain.AjaxResult;
import io.github.lunasaw.voglander.service.vision.runtime.VisionTemplateDraftService;
import io.github.lunasaw.voglander.service.vision.runtime.VisionTemplateDraftService.Detail;
import io.github.lunasaw.voglander.service.vision.runtime.VisionTemplateTrial.Trial;
import io.swagger.v3.oas.annotations.Operation;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Validator;
import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Positive;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import io.github.lunasaw.voglander.web.api.auth.AuthenticatedUserResolver;

@RestController
@RequestMapping("/api/v1/vision/pipeline-templates/drafts")
@ConditionalOnProperty(name = "voglander.vision-runtime.enabled", havingValue = "true")
public class VisionTemplateDraftController extends VisionTemplateHttp {
    private final VisionTemplateDraftService drafts;

    public VisionTemplateDraftController(AuthenticatedUserResolver authentication, Validator validator,
        VisionTemplateDraftService drafts) {
        super(authentication, validator);
        this.drafts = drafts;
    }

    public record CopyReq(String sourceReleaseId, @Pattern(regexp = "COPY|UPGRADE") String mode, String idempotencyKey) { }
    public record SaveReq(@Positive Integer expectedVersion, String templateName,
                          @DecimalMin("0") @DecimalMax("1") BigDecimal confidenceMin) { }
    public record VersionReq(@Positive Integer expectedVersion) { }

    public record VersionVO(String releaseId, String templateId, String templateName, int revision, boolean current,
                            BigDecimal confidenceMin, String pluginVersion) { }
    public record PageVO(List<DraftVO> items, long total, List<VersionVO> versions) { }
    public record SampleVO(String sample, String sha256, boolean hasPerson, BigDecimal confidence) { }
    public record TrialVO(boolean passed, String modelSha256, String graphSha256, List<SampleVO> samples,
                          List<String> events) {
        static TrialVO from(Trial value) {
            return new TrialVO(value.passed(), value.modelSha256(), value.graphSha256(), value.samples().stream()
                .map(row -> new SampleVO(row.sample(), row.sha256(), row.hasPerson(),
                    BigDecimal.valueOf(row.confidence()).stripTrailingZeros())).toList(),
                value.events());
        }
    }

    /** Before a trial or publication the corresponding field is absent, not a null placeholder. */
    public static final class DraftVO extends JSONObject {
        DraftVO(Detail value) {
            put("draftId", value.draftId());
            put("templateId", value.templateId());
            put("sourceReleaseId", value.sourceReleaseId());
            put("mode", value.mode());
            put("templateName", value.templateName());
            put("revision", value.revision());
            put("version", value.version());
            put("state", value.state());
            put("confidenceMin", value.confidenceMin());
            put("pluginVersion", value.pluginVersion());
            if (value.trial() != null) put("trial", TrialVO.from(value.trial()));
            if (value.publishedReleaseId() != null) put("publishedReleaseId", value.publishedReleaseId());
        }
    }

    @GetMapping
    @Operation(summary = "管理员查询未发布草稿和版本，默认第 1 页，每页 20 条，最多 100 条")
    public ResponseEntity<AjaxResult<PageVO>> list(@RequestHeader(value = "Authorization", required = false) String bearer,
        @RequestParam(value = "pageNum", defaultValue = "1") int page,
        @RequestParam(value = "pageSize", defaultValue = "20") int size) {
        long actor = actor(bearer);
        if (page < 1 || size < 1 || size > 100) throw invalid();
        var result = drafts.list(actor, page, size);
        return ok(new PageVO(result.items().stream().map(DraftVO::new).toList(), result.total(),
            result.versions().stream().map(row -> new VersionVO(row.releaseId(), row.templateId(), row.templateName(),
                row.revision(), row.current(), row.confidenceMin(), row.pluginVersion())).toList()));
    }

    @PostMapping
    @Operation(summary = "管理员复制当前版或创建升级草稿，按幂等键回读")
    public ResponseEntity<AjaxResult<DraftVO>> copy(@RequestHeader(value = "Authorization", required = false) String bearer,
        HttpServletRequest request) {
        long actor = actor(bearer);
        var req = VisionDraftRequest.read(request, CopyReq.class, validator);
        return ok(new DraftVO(drafts.copy(actor, identifier(req.sourceReleaseId()), req.mode(), req.idempotencyKey())));
    }

    @GetMapping("/{draftId}/detail")
    @Operation(summary = "管理员查看草稿与已发布结果")
    public ResponseEntity<AjaxResult<DraftVO>> detail(@RequestHeader(value = "Authorization", required = false) String bearer,
        @PathVariable("draftId") String id) {
        return ok(new DraftVO(drafts.get(actor(bearer), identifier(id))));
    }

    @PostMapping("/{draftId}/save")
    @Operation(summary = "管理员保存名称与置信度，原校验与试运行失效")
    public ResponseEntity<AjaxResult<DraftVO>> save(@RequestHeader(value = "Authorization", required = false) String bearer,
        @PathVariable("draftId") String id, HttpServletRequest request) {
        long actor = actor(bearer);
        var req = VisionDraftRequest.read(request, SaveReq.class, validator);
        String name = req.templateName();
        if (name.isEmpty() || name.codePointCount(0, name.length()) > 64 || space(name.codePointAt(0))
            || space(name.codePointBefore(name.length())) || name.codePoints().anyMatch(code ->
                Character.isISOControl(code) || Character.getType(code) == Character.SURROGATE)) throw invalid();
        return ok(new DraftVO(drafts.save(actor, identifier(id), req.expectedVersion(), name, req.confidenceMin())));
    }

    private static boolean space(int code) {
        return Character.isWhitespace(code) || Character.isSpaceChar(code) || code == 0xfeff;
    }

    @PostMapping("/{draftId}/validate")
    @Operation(summary = "管理员校验当前草稿版本及可信制品")
    public ResponseEntity<AjaxResult<DraftVO>> validate(@RequestHeader(value = "Authorization", required = false) String bearer,
        @PathVariable("draftId") String id, HttpServletRequest request) {
        return ok(new DraftVO(drafts.validate(actor(bearer), identifier(id), version(request))));
    }

    @PostMapping("/{draftId}/trial")
    @Operation(summary = "管理员以固定样本隔离试运行，不创建正式任务")
    public ResponseEntity<AjaxResult<DraftVO>> trial(@RequestHeader(value = "Authorization", required = false) String bearer,
        @PathVariable("draftId") String id, HttpServletRequest request) {
        return ok(new DraftVO(drafts.trial(actor(bearer), identifier(id), version(request))));
    }

    @PostMapping("/{draftId}/publish")
    @Operation(summary = "管理员确认发布已通过同版试运行的草稿")
    public ResponseEntity<AjaxResult<DraftVO>> publish(@RequestHeader(value = "Authorization", required = false) String bearer,
        @PathVariable("draftId") String id, HttpServletRequest request) {
        return ok(new DraftVO(drafts.publish(actor(bearer), identifier(id), version(request))));
    }

    private int version(HttpServletRequest request) {
        return VisionDraftRequest.read(request, VersionReq.class, validator).expectedVersion();
    }
}
