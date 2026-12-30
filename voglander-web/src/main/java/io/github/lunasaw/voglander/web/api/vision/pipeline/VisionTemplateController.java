package io.github.lunasaw.voglander.web.api.vision.pipeline;

import java.util.List;
import io.github.lunasaw.voglander.common.domain.AjaxResult;
import io.github.lunasaw.voglander.manager.manager.vision.runtime.VisionTemplateManager.Grant;
import io.github.lunasaw.voglander.service.vision.runtime.VisionTemplateService;
import io.github.lunasaw.voglander.web.api.auth.AuthenticatedUserResolver;
import io.swagger.v3.oas.annotations.Operation;
import jakarta.validation.Validator;
import jakarta.validation.constraints.Pattern;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/vision/pipeline-templates")
@ConditionalOnProperty(name = "voglander.vision-runtime.enabled", havingValue = "true")
public class VisionTemplateController extends VisionTemplateHttp {
    private final VisionTemplateService templates;

    public VisionTemplateController(AuthenticatedUserResolver authentication, Validator validator,
        VisionTemplateService templates) {
        super(authentication, validator);
        this.templates = templates;
    }

    public record TemplateVO(String releaseId, String templateName, int intervalSeconds, boolean canUse, boolean canReview) {
        static TemplateVO from(VisionTemplateService.Template value) {
            return new TemplateVO(value.releaseId(), VisionTemplateService.NAME, 5, value.canUse(), value.canReview());
        }
    }
    public record CatalogVO(boolean canManage, List<TemplateVO> items) { }
    public record GrantReq(@Pattern(regexp = "[1-9][0-9]{0,17}") String userId, String deviceId,
                           String channelId, Boolean canUse, Boolean canReview) { }
    public record GrantVO(String userId, String deviceId, String channelId, boolean canUse, boolean canReview) {
        static GrantVO from(Grant grant) {
            return new GrantVO(Long.toString(grant.userId()), grant.deviceId(), grant.channelId(),
                grant.canUse(), grant.canReview());
        }
    }
    public record ChannelVO(String deviceId, String channelId, String deviceName, String channelName, boolean online) { }

    @GetMapping
    @Operation(summary = "按当前账号的发布、使用和复核权限查询模板")
    public ResponseEntity<AjaxResult<CatalogVO>> list(@RequestHeader(value = "Authorization", required = false) String bearer) {
        var catalog = templates.list(actor(bearer));
        return ok(new CatalogVO(catalog.canManage(), catalog.items().stream().map(TemplateVO::from).toList()));
    }

    @PostMapping("/publish")
    @Operation(summary = "站点管理员发布内置人员出现检测，重复发布复用原版")
    public ResponseEntity<AjaxResult<TemplateVO>> publish(@RequestHeader(value = "Authorization", required = false) String bearer,
        @RequestBody(required = false) byte[] bytes) {
        long actor = actor(bearer);
        if (bytes != null && bytes.length > 0) throw invalid();
        return ok(TemplateVO.from(templates.publish(actor)));
    }

    @GetMapping("/{releaseId}/grants")
    @Operation(summary = "站点管理员读取指定发布版的账号和通道授权")
    public ResponseEntity<AjaxResult<List<GrantVO>>> grants(@RequestHeader(value = "Authorization", required = false) String bearer,
        @PathVariable("releaseId") String release) {
        return ok(templates.grants(actor(bearer), identifier(release)).stream().map(GrantVO::from).toList());
    }

    @PostMapping("/{releaseId}/grants")
    @Operation(summary = "站点管理员修改单个账号的单通道授权，两项均关闭即撤销")
    public ResponseEntity<AjaxResult<GrantVO>> assign(@RequestHeader(value = "Authorization", required = false) String bearer,
        @PathVariable("releaseId") String release, @RequestBody byte[] bytes) {
        long actor = actor(bearer);
        var req = body(bytes, GrantReq.class);
        var grant = new Grant(Long.parseLong(req.userId()), identifier(req.deviceId()), identifier(req.channelId()),
            req.canUse(), req.canReview());
        return ok(GrantVO.from(templates.assign(actor, identifier(release), grant)));
    }

    @GetMapping("/{releaseId}/channels")
    @Operation(summary = "列出本账号可使用的已授权通道及当前在线状态")
    public ResponseEntity<AjaxResult<List<ChannelVO>>> channels(@RequestHeader(value = "Authorization", required = false) String bearer,
        @PathVariable("releaseId") String release) {
        return ok(templates.channels(actor(bearer), identifier(release)).stream().map(row ->
            new ChannelVO(row.deviceId(), row.channelId(), row.deviceName(), row.channelName(), row.online())).toList());
    }
}
