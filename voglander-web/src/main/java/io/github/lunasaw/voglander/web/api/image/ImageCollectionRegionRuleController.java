package io.github.lunasaw.voglander.web.api.image;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import io.github.lunasaw.voglander.common.constant.ApiConstant;
import io.github.lunasaw.voglander.common.domain.AjaxResult;
import io.github.lunasaw.voglander.common.exception.ServiceException;
import io.github.lunasaw.voglander.common.exception.ServiceExceptionEnum;
import io.github.lunasaw.voglander.service.image.ImageCollectionRegionRuleService;
import io.github.lunasaw.voglander.service.image.ImageCollectionRegionRuleService.CreateCommand;
import io.github.lunasaw.voglander.web.api.image.assembler.ImageCollectionWebAssembler;
import io.github.lunasaw.voglander.web.api.image.vo.ImageCollectionRegionRuleCapabilitiesVO;
import io.github.lunasaw.voglander.web.api.image.vo.ImageCollectionRegionRulePageVO;
import io.github.lunasaw.voglander.web.api.image.vo.ImageCollectionRegionRuleVO;

@RestController
@ConditionalOnProperty(prefix = "voglander.image", name = "enabled", havingValue = "true", matchIfMissing = true)
@RequestMapping(ApiConstant.API_INDEX_V1 + "/image-collection-region-rules")
public class ImageCollectionRegionRuleController {
    private final ImageActorResolver auth;
    private final ImageCollectionRegionRuleService service;

    public ImageCollectionRegionRuleController(ImageActorResolver auth, ImageCollectionRegionRuleService service) {
        this.auth = auth;
        this.service = service;
    }

    @GetMapping("/capabilities")
    public ResponseEntity<AjaxResult<ImageCollectionRegionRuleCapabilitiesVO>> capabilities(
        @RequestHeader(value = "Authorization", required = false) String bearer) {
        return view(ImageCollectionWebAssembler.toCapabilitiesVO(service.capabilities(admin(bearer))));
    }

    @PostMapping
    public ResponseEntity<AjaxResult<ImageCollectionRegionRuleVO>> create(
        @RequestHeader(value = "Authorization", required = false) String bearer,
        @RequestHeader(value = "Idempotency-Key", required = false) String key, @RequestBody CreateCommand input) {
        return view(ImageCollectionWebAssembler.toRuleVO(service.create(admin(bearer), key, input)));
    }

    @GetMapping
    public ResponseEntity<AjaxResult<ImageCollectionRegionRulePageVO>> list(
        @RequestHeader(value = "Authorization", required = false) String bearer,
        @RequestParam(required = false) String after, @RequestParam(defaultValue = "50") int limit) {
        return view(ImageCollectionWebAssembler.toRulePageVO(service.list(admin(bearer), after, limit)));
    }

    @GetMapping("/{id}")
    public ResponseEntity<AjaxResult<ImageCollectionRegionRuleVO>> detail(
        @RequestHeader(value = "Authorization", required = false) String bearer, @PathVariable String id) {
        return view(ImageCollectionWebAssembler.toRuleVO(service.detail(admin(bearer), id)));
    }

    @PostMapping("/{id}/disable")
    public ResponseEntity<AjaxResult<ImageCollectionRegionRuleVO>> disable(
        @RequestHeader(value = "Authorization", required = false) String bearer, @PathVariable String id) {
        return view(ImageCollectionWebAssembler.toRuleVO(service.disable(admin(bearer), id)));
    }

    private long admin(String bearer) {
        var user = auth.resolve(bearer);
        // Match the site's existing active site-administrator predicate until device ACLs exist.
        if (!Long.valueOf(1).equals(user.getId()) || !Integer.valueOf(1).equals(user.getStatus())) {
            throw new ServiceException(403, "仅启用的站点管理员可管理区域采集规则");
        }
        return user.getId();
    }

    @ExceptionHandler(ServiceException.class)
    public ResponseEntity<AjaxResult<Void>> rejected(ServiceException error) {
        int status = error.getCode() == ServiceExceptionEnum.LOGIN_REQUIRED.getCode() ? 401 : switch (error.getCode()) {
            case 401, 403, 404, 409 -> error.getCode();
            default -> 400;
        };
        return ResponseEntity.status(status).cacheControl(CacheControl.noStore())
            .body(AjaxResult.error(status, error.getMessage()));
    }

    private static <T> ResponseEntity<AjaxResult<T>> view(T result) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(AjaxResult.success(result));
    }
}
