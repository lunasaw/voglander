package io.github.lunasaw.voglander.web.api.image;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import io.github.lunasaw.voglander.common.domain.AjaxResult;
import io.github.lunasaw.voglander.common.exception.ServiceException;
import io.github.lunasaw.voglander.manager.service.AuthService;
import io.github.lunasaw.voglander.service.image.ImageCollectionRegionService;
import io.github.lunasaw.voglander.service.image.ImageCollectionRegionService.Replacement;
import io.github.lunasaw.voglander.service.image.ImageCollectionRegionService.Settings;
import io.github.lunasaw.voglander.web.api.vision.VisionController;

import static org.springframework.http.HttpStatus.FORBIDDEN;

@RestController
@ConditionalOnProperty(prefix = "voglander.image", name = "enabled", havingValue = "true", matchIfMissing = true)
@RequestMapping("/business-settings/image-collection-regions")
public class ImageCollectionRegionSettingsController {
    private final AuthService auth;
    private final ImageCollectionRegionService service;

    public ImageCollectionRegionSettingsController(AuthService auth, ImageCollectionRegionService service) {
        this.auth = auth;
        this.service = service;
    }

    @GetMapping
    public ResponseEntity<AjaxResult<Settings>> get(@RequestHeader(value = "Authorization", required = false) String token) {
        requireAdmin(token);
        return view(service.settings());
    }

    @PutMapping
    public ResponseEntity<AjaxResult<Settings>> put(@RequestHeader(value = "Authorization", required = false) String token,
        @RequestBody Replacement body) {
        requireAdmin(token);
        if (body.bindings() != null && !body.bindings().isEmpty()) {
            throw new ServiceException(409, "请刷新管理页面，重新确认目录后保存绑定");
        }
        return view(service.replace(body));
    }

    @PutMapping("/confirmed")
    public ResponseEntity<AjaxResult<Settings>> confirmed(@RequestHeader(value = "Authorization", required = false) String token,
        @RequestBody Replacement body) {
        requireAdmin(token);
        return view(service.replace(body));
    }

    @ExceptionHandler(ResponseStatusException.class)
    public ResponseEntity<AjaxResult<Void>> rejected(ResponseStatusException error) {
        return ResponseEntity.status(error.getStatusCode()).cacheControl(CacheControl.noStore())
            .body(AjaxResult.error(error.getStatusCode().value(), error.getReason()));
    }

    @ExceptionHandler(ServiceException.class)
    public ResponseEntity<AjaxResult<Void>> invalid(ServiceException error) {
        int status = error.getCode() == 409 ? 409 : 400;
        return ResponseEntity.status(status).cacheControl(CacheControl.noStore())
            .body(AjaxResult.error(status, error.getMessage()));
    }

    private void requireAdmin(String token) {
        if (!VisionController.canManage(auth, token)) {
            throw new ResponseStatusException(FORBIDDEN, "仅站点管理员可管理采集机位区划");
        }
    }

    private ResponseEntity<AjaxResult<Settings>> view(Settings settings) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(AjaxResult.success(settings));
    }
}
