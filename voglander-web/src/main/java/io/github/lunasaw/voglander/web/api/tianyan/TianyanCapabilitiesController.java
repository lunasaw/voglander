package io.github.lunasaw.voglander.web.api.tianyan;

import java.time.Instant;
import java.util.List;
import java.util.Map;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

import io.github.lunasaw.voglander.common.domain.AjaxResult;
import io.github.lunasaw.voglander.service.tianyan.TianyanActors;
import io.github.lunasaw.voglander.service.tianyan.TianyanRegionCatalog;
import io.github.lunasaw.voglander.web.api.auth.AuthenticatedUserResolver;

@RestController
public class TianyanCapabilitiesController {
    static final String BASE="/api/tianyan/v1";
    private final AuthenticatedUserResolver auth;
    private final TianyanActors actors;
    private final TianyanRegionCatalog regions;

    public TianyanCapabilitiesController(AuthenticatedUserResolver auth,TianyanActors actors,TianyanRegionCatalog regions) {
        this.auth=auth;this.actors=actors;this.regions=regions;
    }

    @GetMapping({BASE+"/capabilities","/tianyan/v1/capabilities"})
    public AjaxResult<Map<String,Object>> capabilities(@RequestHeader(value="Authorization",required=false) String authorization) {
        String owner=auth.resolveBearer(authorization).getId().toString();
        boolean visible=actors.allows(owner);
        return AjaxResult.success(Map.of("enabled",visible,"reason",visible?"SYNTHETIC_ONLY":"DISABLED",
            "schemaVersion","v1","regionVersion",regions.version(),"routeModes",visible?List.of("DRIVING","WALKING"):List.of(),
            "evidenceKinds",visible?List.of("IMAGE","RECORDING"):List.of(),"serverTime",Instant.now().toString(),
            "limits",Map.of("eventPage",200,"activeTasks",6)));
    }
}
