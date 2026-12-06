package io.github.lunasaw.voglander.web.api.tianyan;

import io.github.lunasaw.voglander.common.domain.AjaxResult;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** Avoid a generic HTTP-200 error envelope for disabled workbench routes. */
@RestController
@ConditionalOnProperty(prefix="voglander.tianyan",name="enabled",havingValue="false",matchIfMissing=true)
public class TianyanDisabledController {
    @RequestMapping({"/api/tianyan/v1/**","/tianyan/v1/**"})
    public ResponseEntity<AjaxResult<?>> unavailable() {
        return ResponseEntity.status(HttpStatus.NOT_FOUND).cacheControl(CacheControl.noStore())
            .body(AjaxResult.error(HttpStatus.NOT_FOUND.value(),"天眼功能未启用"));
    }
}
