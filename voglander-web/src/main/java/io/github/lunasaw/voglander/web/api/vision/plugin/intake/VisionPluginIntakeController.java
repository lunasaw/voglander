package io.github.lunasaw.voglander.web.api.vision.plugin.intake;

import io.github.lunasaw.voglander.common.domain.AjaxResult;
import io.github.lunasaw.voglander.manager.service.AuthService;
import io.github.lunasaw.voglander.web.api.vision.VisionController;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.*;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping({"/api/v1/vision/plugin-imports","/v1/vision/plugin-imports"})
@ConditionalOnProperty(prefix = "voglander.vision-plugins", name={"enabled","intake.enabled"}, havingValue="true")
public class VisionPluginIntakeController {
    private final AuthService auth;
    private final VisionPluginIntake intake;
    public VisionPluginIntakeController(AuthService auth,VisionPluginIntake intake) {
        this.auth=auth;
        this.intake=intake;
    }

    // Raw bounded ZIP stream: no file name, URL, folder, or receipt payload can be submitted.
    @PostMapping(consumes="application/zip")
    public ResponseEntity<AjaxResult<VisionPluginIntake.Ticket>> upload(
        @RequestHeader(value="Authorization",required=false) String token,HttpServletRequest request) throws IOException {
        requireAdmin(token);
        if(request.getQueryString()!=null || (request.getHeader("Content-Encoding")!=null
            && !"identity".equalsIgnoreCase(request.getHeader("Content-Encoding")))) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"只接受原始 ZIP，不接受地址或额外参数");
        }
        long length=request.getContentLengthLong();
        if(length<1) throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"需要合法的 Content-Length");
        try(var source=request.getInputStream()) {
            return ResponseEntity.status(HttpStatus.ACCEPTED).cacheControl(CacheControl.noStore())
                .body(AjaxResult.success(intake.stage(length,source)));
        }
    }

    @GetMapping("/{ticket}")
    public ResponseEntity<AjaxResult<VisionPluginIntake.Ticket>> read(
        @RequestHeader(value="Authorization",required=false) String token,@PathVariable("ticket") String ticket) {
        requireAdmin(token);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(AjaxResult.success(intake.read(ticket)));
    }

    @ExceptionHandler(ResponseStatusException.class)
    public ResponseEntity<AjaxResult<Void>> fail(ResponseStatusException exception) {
        return ResponseEntity.status(exception.getStatusCode()).cacheControl(CacheControl.noStore())
            .body(AjaxResult.error(exception.getStatusCode().value(),exception.getReason()));
    }

    private void requireAdmin(String token) {
        if(!VisionController.canManage(auth,token)) throw new ResponseStatusException(HttpStatus.FORBIDDEN,"仅站点管理员可接收插件制品");
    }
}
