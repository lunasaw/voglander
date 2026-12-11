package io.github.lunasaw.voglander.web.api.vision.plugin.intake;

import io.github.lunasaw.voglander.common.domain.AjaxResult;
import io.github.lunasaw.voglander.manager.service.AuthService;
import io.github.lunasaw.voglander.web.api.vision.VisionController;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.*;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping({"/api/v1/vision/plugin-imports","/v1/vision/plugin-imports"})
@ConditionalOnProperty(prefix="voglander.vision-plugins",name={"enabled","intake.enabled","intake.transport-enabled"},havingValue="true")
public class VisionPluginValidationController {
    private final AuthService auth;
    private final VisionPluginValidatorTransport transport;

    public VisionPluginValidationController(AuthService auth,VisionPluginValidatorTransport transport) {
        this.auth=auth;
        this.transport=transport;
    }

    @PostMapping("/{ticket}/validate")
    public ResponseEntity<AjaxResult<VisionPluginIntake.Ticket>> validate(@PathVariable("ticket") String ticket,
        @RequestHeader(value="Authorization",required=false) String bearer,HttpServletRequest request) {
        if(!VisionController.canManage(auth,bearer)) throw new ResponseStatusException(HttpStatus.FORBIDDEN,"仅站点管理员可验证制品");
        if(request.getQueryString()!=null || request.getContentLengthLong()>0 || request.getHeader("Transfer-Encoding")!=null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"验证请求只接受站点内票据");
        }
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(AjaxResult.success(transport.validate(ticket)));
    }

    @ExceptionHandler(ResponseStatusException.class)
    public ResponseEntity<AjaxResult<Void>> fail(ResponseStatusException exception) {
        return ResponseEntity.status(exception.getStatusCode()).cacheControl(CacheControl.noStore())
            .body(AjaxResult.error(exception.getStatusCode().value(),exception.getReason()));
    }
}
