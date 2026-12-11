package io.github.lunasaw.voglander.web.api.vision.plugin.events;

import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.StreamReadConstraints;
import com.fasterxml.jackson.core.StreamReadFeature;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.lunasaw.voglander.common.constant.task.TaskConstant;
import io.github.lunasaw.voglander.common.exception.ServiceException;
import io.github.lunasaw.voglander.manager.domaon.dto.UserDTO;
import io.github.lunasaw.voglander.service.vision.plugin.events.VisionPluginTaskPlanning;
import io.github.lunasaw.voglander.web.api.auth.AuthenticatedUserResolver;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import java.io.IOException;
import java.sql.SQLException;
import java.util.List;
import java.util.Set;

@RestController
@RequestMapping(value="/api/v1/vision/plugins/tasks",produces=MediaType.APPLICATION_JSON_VALUE)
@ConditionalOnProperty(prefix="voglander.vision.plugins",name="task-planning-enabled",havingValue="true")
public final class VisionPluginTasksController {
    private static final int MAX_BYTES=4096;
    private static final Set<String> FIELDS=Set.of("title","pluginId","version","detectorId","profileId","regionCode","regionVersion");
    private static final ObjectMapper JSON=new ObjectMapper(JsonFactory.builder()
        .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
        .streamReadConstraints(StreamReadConstraints.builder().maxNestingDepth(4).maxStringLength(512).build()).build())
        .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    private final AuthenticatedUserResolver authentication;
    private final VisionPluginTaskPlanning planner;

    public VisionPluginTasksController(AuthenticatedUserResolver authentication,VisionPluginTaskPlanning planner) {
        this.authentication=authentication;
        this.planner=planner;
    }

    @GetMapping("/capabilities")
    public ResponseEntity<VisionPluginTaskPlanning.Capability> capabilities(
        @RequestHeader(value="Authorization",required=false) String bearer) {
        var actor=actor(bearer,false);
        return reply(200,call(()->{
            var scope=planner.capabilities();
            return scope.createAvailable() && !actor.getPermissions().contains(TaskConstant.PERMISSION_CONTROL)
                ? new VisionPluginTaskPlanning.Capability(false,false,false,"TASK_CONTROL_REQUIRED") : scope;
        }));
    }

    @GetMapping("/catalog")
    public ResponseEntity<List<VisionPluginTaskPlanning.Choice>> catalog(
        @RequestHeader(value="Authorization",required=false) String bearer) {
        actor(bearer,false);
        return reply(200,call(planner::catalog));
    }

    @GetMapping
    public ResponseEntity<List<VisionPluginTaskPlanning.Item>> list(
        @RequestHeader(value="Authorization",required=false) String bearer,
        @RequestParam(value="limit",defaultValue="50") int limit) {
        var actor=actor(bearer,false);
        return reply(200,call(()->planner.list(actor.getId(),limit)));
    }

    @GetMapping("/{task}")
    public ResponseEntity<VisionPluginTaskPlanning.Item> detail(
        @RequestHeader(value="Authorization",required=false) String bearer,@PathVariable("task") String task) {
        var actor=actor(bearer,false);
        return reply(200,call(()->planner.detail(actor.getId(),task))
            .orElseThrow(()->new ResponseStatusException(HttpStatus.NOT_FOUND)));
    }

    @PostMapping(consumes=MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<VisionPluginTaskPlanning.Item> create(
        @RequestHeader(value="Authorization",required=false) String bearer,
        @RequestHeader(value="Idempotency-Key",required=false) String key,HttpServletRequest request) {
        var actor=actor(bearer,true);
        var plan=parse(request);
        var result=call(()->planner.create(actor.getId(),key,plan));
        return reply(result.created()?201:200,result.item());
    }

    private UserDTO actor(String bearer,boolean write) {
        UserDTO result;
        try{result=authentication.resolveBearer(bearer);}
        catch(ServiceException invalid){throw new ResponseStatusException(HttpStatus.UNAUTHORIZED);}
        if(!Integer.valueOf(1).equals(result.getStatus())||result.getId()==null||result.getId()<1||result.getPermissions()==null
            ||!result.getPermissions().contains(TaskConstant.PERMISSION_QUERY)
            ||(write&&!result.getPermissions().contains(TaskConstant.PERMISSION_CONTROL)))
            throw new ResponseStatusException(HttpStatus.FORBIDDEN);
        return result;
    }

    private static VisionPluginTaskPlanning.Request parse(HttpServletRequest request){
        if(request.getContentLengthLong()>MAX_BYTES) throw new ResponseStatusException(HttpStatus.PAYLOAD_TOO_LARGE);
        try{
            byte[] body=request.getInputStream().readNBytes(MAX_BYTES+1);
            if(body.length>MAX_BYTES) throw new ResponseStatusException(HttpStatus.PAYLOAD_TOO_LARGE);
            JsonNode root=JSON.readTree(body);
            if(root==null || !root.isObject()) throw invalid();
            var names=root.fieldNames();
            while(names.hasNext()){
                var key=names.next();
                if(!FIELDS.contains(key) || !root.path(key).isTextual()) throw invalid();
            }
            return new VisionPluginTaskPlanning.Request(text(root,"title"),text(root,"pluginId"),text(root,"version"),
                text(root,"detectorId"),text(root,"profileId"),text(root,"regionCode"),text(root,"regionVersion"));
        }catch(IOException bad){throw invalid();}
    }

    private static String text(JsonNode obj,String field){return obj.path(field).textValue();}
    private static ResponseStatusException invalid(){return new ResponseStatusException(HttpStatus.BAD_REQUEST,"INVALID_VISION_TASK_PLAN");}
    private static <T> ResponseEntity<T> reply(int status,T body){
        return ResponseEntity.status(status).header("Cache-Control","no-store").body(body);
    }
    @FunctionalInterface private interface SqlAction<T>{T run()throws SQLException;}
    private static <T> T call(SqlAction<T> action){
        try{return action.run();}
        catch(VisionPluginTaskPlanning.Refused e){throw new ResponseStatusException(HttpStatusCode.valueOf(e.status()),e.getMessage());}
        catch(SQLException unavailable){throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,"VISION_TASK_STORE_UNAVAILABLE");}
    }
}
