package io.github.lunasaw.voglander.web.api.vision.plugin.events;

import io.github.lunasaw.voglander.common.exception.ServiceException;
import io.github.lunasaw.voglander.common.constant.task.TaskConstant;
import io.github.lunasaw.voglander.manager.domaon.dto.UserDTO;
import io.github.lunasaw.voglander.service.vision.plugin.events.VisionClipEvidence;
import io.github.lunasaw.voglander.service.vision.plugin.events.VisionPluginEventReader;
import io.github.lunasaw.voglander.web.api.auth.AuthenticatedUserResolver;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import javax.sql.DataSource;
import java.io.IOException;
import java.sql.SQLException;
import java.time.Clock;
import java.util.concurrent.Semaphore;
import java.util.regex.Pattern;

/** Per-request bearer + same site/current task-owner authorization. Holds only bounded short clips, not archive streaming. */
@RestController
@RequestMapping("/api/v1/vision/plugins/tasks/{task}/events")
@ConditionalOnProperty(prefix="voglander.vision.plugins",name="evidence-read-enabled",havingValue="true")
public final class VisionClipEvidenceController {
    private static final Pattern CURSOR=Pattern.compile("[1-9][0-9]{0,18}");
    private static final Pattern VERSION=Pattern.compile("[a-f0-9]{64}");
    private final AuthenticatedUserResolver authentication;
    private final ObjectProvider<VisionPluginTaskEventAccess> access;
    private final ObjectProvider<VisionClipEvidence.ArchiveProvider> providers;
    private final VisionClipEvidence evidence;
    private final Semaphore bodyBuffers=new Semaphore(2);

    public VisionClipEvidenceController(DataSource data,AuthenticatedUserResolver authentication,
        ObjectProvider<VisionPluginTaskEventAccess> access,ObjectProvider<VisionClipEvidence.ArchiveProvider> providers){
        this.authentication=authentication;this.access=access;this.providers=providers;
        this.evidence=new VisionClipEvidence(data,Clock.systemUTC());
    }

    private record Viewer(long principal,VisionPluginTaskEventAccess.AuthorizedTask scope){}

    public record Capability(boolean available,String reason){}
    public record Grant(String taskId,String eventId,String eventCursor,String mediaPath,long offsetMs,long durationMs,
                        long recordingStartMs,long expiresAtMs){}

    @GetMapping("/evidence-capability")
    public ResponseEntity<Capability> capability(@PathVariable("task") String task,
        @RequestHeader(value="Authorization",required=false) String bearer){
        owner(task,bearer);
        boolean bound=providers.getIfUnique()!=null;
        return ResponseEntity.ok().header("Cache-Control","no-store")
            .body(new Capability(bound,bound?"CHECK_EVENT":"ARCHIVE_SOURCE_UNAVAILABLE"));
    }

    @GetMapping("/{cursor}/evidence")
    public ResponseEntity<Grant> locator(@PathVariable("task") String task,@PathVariable("cursor") String rawCursor,
        @RequestHeader(value="Authorization",required=false) String bearer){
        var viewer=owner(task,bearer);
        var scope=viewer.scope();
        long cursor=cursor(rawCursor);
        var selected=select(scope,cursor,providers.getIfUnique());
        if(!viewer.equals(owner(task,bearer)))throw fail(HttpStatus.FORBIDDEN);
        var b=selected.binding();
        var path="/api/v1/vision/plugins/tasks/"+scope.task()+"/events/"+cursor+"/evidence/clip/"+selected.version();
        return ResponseEntity.ok().header("Cache-Control","no-store").header("Referrer-Policy","no-referrer")
            .body(new Grant(scope.task(),b.eventId(),Long.toString(cursor),path,b.offsetMs(),b.durationMs(),b.recordingStartMs(),b.expiresAtMs()));
    }

    @GetMapping("/{cursor}/evidence/clip/{version}")
    public void clip(@PathVariable("task") String task,@PathVariable("cursor") String rawCursor,
        @PathVariable("version") String version,@RequestHeader(value="Authorization",required=false) String bearer,
        @RequestHeader(value="Range",required=false) String range,HttpServletRequest request,HttpServletResponse response)throws IOException{
        var before=owner(task,bearer);
        if(!"GET".equals(request.getMethod())) {
            response.setStatus(405);
            response.setHeader("Allow","GET");
            response.setHeader("Cache-Control","no-store");
            return;
        }
        long cursor=cursor(rawCursor);
        if(!VERSION.matcher(version).matches())throw fail(HttpStatus.NOT_FOUND);
        var provider=providers.getIfUnique();
        var selected=select(before.scope(),cursor,provider);
        if(!version.equals(selected.version()))throw fail(HttpStatus.NOT_FOUND);
        if(range!=null){
            response.setStatus(416);
            response.setHeader("Cache-Control","no-store");
            response.setHeader("Accept-Ranges","none");
            response.setHeader("Content-Range","bytes */"+selected.binding().length());
            return;
        }
        if(!bodyBuffers.tryAcquire())throw fail(HttpStatus.TOO_MANY_REQUESTS);
        try{
            byte[] bytes;
            try{bytes=evidence.read(provider,selected);}
            catch(IOException unavailable){throw fail(HttpStatus.NOT_FOUND);}
            // Re-auth and reselect after reading, before streaming any bytes. Require the original
            // owner-site grant and exact archive version, even if the task/clip changed in flight.
            var after=owner(task,bearer);
            if(!before.equals(after))throw fail(HttpStatus.FORBIDDEN);
            var current=select(after.scope(),cursor,provider);
            if(!current.equals(selected))throw fail(HttpStatus.NOT_FOUND);
            response.setStatus(200);
            response.setContentType(selected.binding().mediaType());
            response.setContentLength(bytes.length);
            response.setHeader("Cache-Control","no-store");
            response.setHeader("X-Content-Type-Options","nosniff");
            response.setHeader("Cross-Origin-Resource-Policy","same-origin");
            response.setHeader("Referrer-Policy","no-referrer");
            response.setHeader("Accept-Ranges","none");
            response.getOutputStream().write(bytes);
        }finally{bodyBuffers.release();}
    }

    private VisionClipEvidence.Selected select(VisionPluginTaskEventAccess.AuthorizedTask scope,long cursor,
        VisionClipEvidence.ArchiveProvider provider){
        try{return evidence.find(scope.site(),scope.task(),cursor,provider).orElseThrow(()->fail(HttpStatus.NOT_FOUND));}
        catch(IOException unavailable){throw fail(HttpStatus.NOT_FOUND);}
        catch(SQLException unavailable){throw fail(HttpStatus.SERVICE_UNAVAILABLE);}
    }

    private Viewer owner(String task,String bearer){
        UserDTO actor;
        try{actor=authentication.resolveBearer(bearer);}
        catch(ServiceException denied){throw fail(HttpStatus.UNAUTHORIZED);}
        var policy=access.getIfUnique();
        if(actor.getId()==null||actor.getId()<1||!Integer.valueOf(1).equals(actor.getStatus())
            ||actor.getPermissions()==null||!actor.getPermissions().contains(TaskConstant.PERMISSION_QUERY)
            ||policy==null||!VisionPluginEventReader.validId(task))throw fail(HttpStatus.FORBIDDEN);
        var scope=policy.authorize(actor,task).filter(grant->grant.task().equals(task))
            .orElseThrow(()->fail(HttpStatus.FORBIDDEN));
        return new Viewer(actor.getId(),scope);
    }

    private static long cursor(String text){
        if(CURSOR.matcher(text).matches()){
            try{return Long.parseLong(text);}catch(NumberFormatException invalid){ /* reject below */ }
        }
        throw fail(HttpStatus.NOT_FOUND);
    }

    private static Rejected fail(HttpStatus status){return new Rejected(status);}
    private static final class Rejected extends RuntimeException {
        final HttpStatus status;
        Rejected(HttpStatus status){this.status=status;}
    }
    @ExceptionHandler(Rejected.class)
    public ResponseEntity<Void> noDetails(Rejected problem){
        return ResponseEntity.status(problem.status).header("Cache-Control","no-store")
            .header("X-Content-Type-Options","nosniff").build();
    }
}
