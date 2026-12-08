package io.github.lunasaw.voglander.web.api.business.startup;

import io.github.lunasaw.voglander.common.domain.AjaxResult;
import io.github.lunasaw.voglander.manager.service.AuthService;
import io.github.lunasaw.voglander.web.api.vision.VisionController;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/business-settings/startup-analysis")
public class StartupAnalysisController {
    private final AuthService auth;
    private final StartupAnalysis analysis;
    public StartupAnalysisController(AuthService auth, StartupAnalysis analysis) {
        this.auth = auth;
        this.analysis = analysis;
    }

    @GetMapping
    public ResponseEntity<AjaxResult<StartupAnalysis.Snapshot>> get(
        @RequestHeader(value="Authorization", required=false) String token) {
        if (!VisionController.canManage(auth, token)) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).cacheControl(CacheControl.noStore())
                .body(AjaxResult.error(HttpStatus.FORBIDDEN.value(), "仅站点管理员"));
        }
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(AjaxResult.success(analysis.snapshot()));
    }
}
