package io.github.lunasaw.voglander.web.api.tianyan;

import static io.github.lunasaw.voglander.web.api.tianyan.TianyanCapabilitiesController.BASE;

import java.time.Instant;
import java.util.Map;
import java.util.UUID;

import io.github.lunasaw.voglander.common.domain.AjaxResult;
import io.github.lunasaw.voglander.common.exception.ServiceException;
import io.github.lunasaw.voglander.common.exception.ServiceExceptionEnum;
import io.github.lunasaw.voglander.service.tianyan.TianyanApplication;
import io.github.lunasaw.voglander.service.tianyan.TianyanApplication.CreateTask;
import io.github.lunasaw.voglander.service.tianyan.TianyanApplication.Failure;
import io.github.lunasaw.voglander.service.tianyan.TianyanApplication.Filters;
import io.github.lunasaw.voglander.service.tianyan.AdministrativeRegionLookup;
import io.github.lunasaw.voglander.service.tianyan.TianyanReferenceRoutes;
import io.github.lunasaw.voglander.web.api.auth.AuthenticatedUserResolver;
import io.github.lunasaw.voglander.web.api.device.map.AmapProxyController;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.core.io.ClassPathResource;
import org.springframework.core.io.Resource;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.ModelAttribute;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

@RestController
@RequestMapping({BASE,"/tianyan/v1"})
@ConditionalOnProperty(prefix = "voglander.tianyan", name = "enabled", havingValue = "true")
public class TianyanController {
    private final AuthenticatedUserResolver auth;
    private final TianyanApplication app;
    private final TianyanStreams streams;
    private final TianyanReferenceRoutes routes;
    private final ObjectProvider<AmapProxyController> mapProxy;

    public TianyanController(AuthenticatedUserResolver auth,TianyanApplication app,TianyanStreams streams,TianyanReferenceRoutes routes,
        ObjectProvider<AmapProxyController> mapProxy) {
        this.auth=auth;this.app=app;this.streams=streams;this.routes=routes;this.mapProxy=mapProxy;
    }

    private String owner(String bearer) { return auth.resolveBearer(bearer).getId().toString(); }

    @GetMapping("/map-config")
    public ResponseEntity<AjaxResult<Map<String,String>>> mapConfig(
        @RequestHeader(value="Authorization",required=false) String bearer) {
        app.admit(owner(bearer));
        var proxy=mapProxy.getIfAvailable();
        Map<String,String> data=proxy==null?Map.of("reason","MAP_DISABLED"):
            proxy.browserKey().map(key->Map.of("webKey",key)).orElseGet(()->Map.of("reason","MAP_NOT_CONFIGURED"));
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(AjaxResult.success(data));
    }

    @GetMapping("/regions")
    public AjaxResult<?> regions(@RequestHeader(value="Authorization",required=false) String bearer,
        @RequestParam(required=false) String parentCode,@RequestParam(required=false) String q,
        @RequestParam(required=false) String version,@RequestParam(required=false) Integer limit,@RequestParam(required=false) String cursor) {
        return AjaxResult.success(app.regions(owner(bearer),parentCode,q,version,limit,cursor));
    }

    @org.springframework.beans.factory.annotation.Autowired
    private AdministrativeRegionLookup regionLookup;

    @GetMapping("/regions/lookup")
    public AjaxResult<AdministrativeRegionLookup.Result> lookup(@RequestHeader(value="Authorization",required=false) String bearer,
        @RequestParam String q, @RequestParam(required=false) String regionVersion, @RequestParam(required=false) String source) {
        app.admit(owner(bearer));
        return AjaxResult.success(regionLookup.lookup(q,regionVersion,source));
    }

    @GetMapping("/regions/{code}/neighbors")
    public AjaxResult<?> neighbors(@RequestHeader(value="Authorization",required=false) String bearer,@PathVariable String code,
        @RequestParam(required=false) String version) {
        return AjaxResult.success(app.neighbors(owner(bearer),code,version));
    }

    @GetMapping("/events")
    public AjaxResult<?> events(@RequestHeader(value="Authorization",required=false) String bearer,@ModelAttribute Filters filters) {
        return AjaxResult.success(app.events(owner(bearer),filters));
    }

    @GetMapping("/event-aggregates")
    public AjaxResult<?> aggregates(@RequestHeader(value="Authorization",required=false) String bearer,@ModelAttribute Filters filters) {
        return AjaxResult.success(app.aggregates(owner(bearer),filters));
    }

    @GetMapping("/recent-evidence")
    public AjaxResult<?> recent(@RequestHeader(value="Authorization",required=false) String bearer,@ModelAttribute Filters filters) {
        return AjaxResult.success(app.recentEvidence(owner(bearer),filters));
    }

    @PostMapping("/tasks")
    public ResponseEntity<AjaxResult<?>> create(@RequestHeader(value="Authorization",required=false) String bearer,
        @RequestHeader(value="Idempotency-Key",required=false) String key,@RequestBody CreateTask request) {
        return ResponseEntity.status(HttpStatus.CREATED).body(AjaxResult.success(app.create(owner(bearer),key,request)));
    }

    @GetMapping("/tasks")
    public AjaxResult<?> tasks(@RequestHeader(value="Authorization",required=false) String bearer,@RequestParam(required=false) String state,
        @RequestParam(required=false) Integer limit,@RequestParam(required=false) String cursor) {
        return AjaxResult.success(app.tasks(owner(bearer),state,limit,cursor));
    }

    @GetMapping("/tasks/{taskId}")
    public AjaxResult<?> task(@RequestHeader(value="Authorization",required=false) String bearer,@PathVariable String taskId) {
        return AjaxResult.success(app.task(owner(bearer),taskId));
    }

    @PostMapping("/tasks/{taskId}:stop")
    public ResponseEntity<AjaxResult<?>> stop(@RequestHeader(value="Authorization",required=false) String bearer,@PathVariable String taskId,
        @RequestHeader(value="Idempotency-Key",required=false) String key) {
        var data=app.stop(owner(bearer),taskId,key);
        return ResponseEntity.status("STOPPING".equals(data.get("state"))?202:200).body(AjaxResult.success(data));
    }

    @GetMapping("/tasks/{taskId}/observations")
    public AjaxResult<?> observations(@RequestHeader(value="Authorization",required=false) String bearer,@PathVariable String taskId,
        @RequestParam(required=false) Instant from,@RequestParam(required=false) Instant to,
        @RequestParam(required=false) Integer limit,@RequestParam(required=false) String before) {
        return AjaxResult.success(app.observations(owner(bearer),taskId,from,to,limit,before));
    }

    public record EvidenceOpen(String kind) {}
    public record RouteRequest(String fromObservationId,String toObservationId) {}

    @PostMapping("/evidence/{evidenceId}:open")
    public AjaxResult<?> open(@RequestHeader(value="Authorization",required=false) String bearer,@PathVariable String evidenceId,@RequestBody EvidenceOpen request) {
        return AjaxResult.success(app.openEvidence(owner(bearer),evidenceId,request.kind));
    }

    @GetMapping("/media/{ticket}")
    public ResponseEntity<Resource> media(@PathVariable String ticket) {
        var content=app.readMedia(ticket);
        boolean still=content.kind().equals("IMAGE");
        Resource r=new ClassPathResource("tianyan-demo/"+content.assetId()+(still?".png":".mp4"));
        if(!r.exists()) throw TianyanApplication.missing();
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
            .contentType(still?MediaType.IMAGE_PNG:MediaType.valueOf("video/mp4")).body(r);
    }

    @PostMapping("/tasks/{taskId}/reference-routes:resolve")
    public AjaxResult<?> routes(@RequestHeader(value="Authorization",required=false) String bearer,@PathVariable String taskId,@RequestBody RouteRequest request) {
        return AjaxResult.success(routes.resolve(app.route(owner(bearer),taskId,request.fromObservationId,request.toObservationId)));
    }

    // Authorize before negotiating a success stream. Rejected bearer/task reads always return JSON denial,
    // including clients that used a default application/json Accept header.
    @GetMapping("/feed")
    public ResponseEntity<SseEmitter> feed(@RequestHeader(value="Authorization",required=false) String bearer,
        @RequestHeader(value="Last-Event-ID",required=false) String lastEvent,
        @RequestHeader(value="X-Tianyan-Consumer",required=false) String consumer,
        @RequestParam(required=false) String taskId,@RequestParam(required=false) String regionCode,
        @RequestParam(required=false) String after) {
        String owner=owner(bearer);
        var start=app.startFeed(owner,taskId,regionCode,after==null?lastEvent:after);
        return ResponseEntity.ok().contentType(MediaType.TEXT_EVENT_STREAM).cacheControl(CacheControl.noStore()).body(streams.open(bearer,owner,start,consumer));
    }

    @ExceptionHandler(ServiceException.class)
    public ResponseEntity<Map<String,Object>> domainFailure(ServiceException problem) {
        Integer code=problem.getCode();
        boolean unauthenticated=code!=null&&(code.equals(ServiceExceptionEnum.LOGIN_REQUIRED.getCode())
            ||code.equals(ServiceExceptionEnum.TOKEN_INVALID.getCode())||code.equals(ServiceExceptionEnum.TOKEN_EXPIRED.getCode()));
        return failure(unauthenticated?new Failure(401,"AUTHENTICATION_REQUIRED","请先登录")
            :new Failure(503,"TEMPORARILY_UNAVAILABLE","演练服务暂不可用"));
    }

    @ExceptionHandler(Failure.class)
    public ResponseEntity<Map<String,Object>> failure(Failure problem) {
        return ResponseEntity.status(problem.status).contentType(MediaType.APPLICATION_JSON).body(TianyanApplication.fields("code",problem.code,
            "message",problem.getMessage(),"requestId",UUID.randomUUID().toString(),"retryable",problem.status==503||problem.status==429));
    }
}
