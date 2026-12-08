package io.github.lunasaw.voglander.service.vision.plugin.events;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.lunasaw.voglander.common.constant.task.TaskConstant;
import io.github.lunasaw.voglander.common.exception.ServiceException;
import io.github.lunasaw.voglander.manager.domaon.dto.UserDTO;
import io.github.lunasaw.voglander.manager.domaon.dto.task.BizTaskAccessScopeDTO;
import io.github.lunasaw.voglander.manager.domaon.dto.task.BizTaskDTO;
import io.github.lunasaw.voglander.manager.manager.BizTaskManager;
import io.github.lunasaw.voglander.manager.service.AuthService;
import io.github.lunasaw.voglander.service.task.BusinessTaskAuthorizationService;
import io.github.lunasaw.voglander.web.api.auth.AuthenticatedUserResolver;
import io.github.lunasaw.voglander.web.api.task.BusinessTaskController;
import io.github.lunasaw.voglander.web.api.vision.plugin.events.VisionPluginTasksController;
import org.apache.catalina.startup.Tomcat;
import org.junit.jupiter.api.Test;
import org.sqlite.SQLiteDataSource;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.MapPropertySource;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.context.support.AnnotationConfigWebApplicationContext;
import org.springframework.web.servlet.DispatcherServlet;
import org.springframework.web.servlet.config.annotation.EnableWebMvc;

import java.lang.reflect.Proxy;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import static org.junit.jupiter.api.Assertions.*;

final class VisionPluginTaskPlanningHttpTest {
    private static final String TASKS="/api/v1/vision/plugins/tasks";
    private static final String PLAN="""
        {"title":"PRIVATE PLAN","pluginId":"safe.synthetic","version":"1.0.0","detectorId":"fixture.presence","profileId":"linux.cpu"}
        """;
    private static final HttpClient HTTP=HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    private static final ObjectMapper JSON=new ObjectMapper();

    @Test void equalPermissionOwnersCannotSeeEachOthersPrivatePlans() throws Exception {
        var dir=Files.createTempDirectory("vision-task-planning-http-");
        var db=new SQLiteDataSource();
        db.setUrl("jdbc:sqlite:"+dir.resolve("test.db"));
        VisionPluginTaskPlanningSqliteTest.migrate(db);
        VisionPluginTaskPlanningSqliteTest.seedPublished(db);
        try(var web=new Servlet(dir,db,true,true)){
            assertEquals(401,web.hit(TASKS+"/catalog",null,null,null).statusCode());
            assertEquals(403,web.hit(TASKS,"read-only","id-readonly",PLAN).statusCode());
            var caps=web.hit(TASKS+"/capabilities","one",null,null).body();
            assertTrue(caps.contains("\"createAvailable\":true") && caps.contains("\"runtimeAvailable\":false"));
            var catalog=web.hit(TASKS+"/catalog","one",null,null).body();
            assertTrue(catalog.contains("linux.cpu") && !catalog.contains("linux.gpu"));
            assertEquals(400,web.hit(TASKS,"one","bad-url",
                PLAN.replace("\"title\"", "\"streamUrl\":\"https://example.invalid/\",\"title\"")).statusCode());
            assertEquals(400,web.hit(TASKS,"one","bad-coordinates",
                PLAN.replace("\"title\"", "\"coordinates\":[10,20],\"title\"")).statusCode());
            assertEquals(400,web.hit(TASKS,"one","dup",
                PLAN.replace("\"title\"", "\"title\":\"first\",\"title\"")).statusCode());

            var created=web.hit(TASKS,"one","same",PLAN);
            assertEquals(201,created.statusCode());
            var doc=JSON.readTree(created.body());
            assertEquals("WAITING_FOR_RUNTIME",doc.path("state").asText());
            assertEquals("NOT_STARTED",doc.path("deviceEvaluation").asText());
            assertTrue(doc.path("id").asText().startsWith("vplan_"));
            String id=doc.path("id").asText();
            assertEquals(200,web.hit(TASKS,"one","same",PLAN).statusCode());
            assertEquals(200,web.hit(TASKS+"/"+id,"one",null,null).statusCode());
            assertEquals(404,web.hit(TASKS+"/"+id,"two",null,null).statusCode());
            assertEquals("[]",web.hit(TASKS,"two",null,null).body());
            var legacy=web.hit("/api/v1/business-tasks/"+id,"two",null,null);
            assertEquals(404,legacy.statusCode());
            assertEquals(1,web.legacyQueries.get());
            assertFalse(legacy.body().contains("PRIVATE PLAN"));
        }
        try(var web=new Servlet(dir,db,true,false)){
            assertTrue(web.hit(TASKS+"/capabilities","one",null,null).body().contains("\"createAvailable\":false"));
            assertEquals("[]",web.hit(TASKS+"/catalog","one",null,null).body());
            assertEquals(503,web.hit(TASKS,"one","new-provider-not-installed",PLAN).statusCode());
        }
        try(var web=new Servlet(dir,db,false,true)){
            assertEquals(404,web.hit(TASKS+"/catalog","one",null,null).statusCode());
        }
    }

    @Configuration @EnableWebMvc static class Mvc {}
    @RestControllerAdvice(assignableTypes=BusinessTaskController.class)
    static class LegacyErrors {
        @ExceptionHandler(ServiceException.class)
        ResponseEntity<Void> missing(ServiceException e){return ResponseEntity.notFound().build();}
    }

    private static final class Servlet implements AutoCloseable {
        final AtomicInteger legacyQueries=new AtomicInteger();
        private final Tomcat tomcat=new Tomcat();
        private final AnnotationConfigWebApplicationContext spring=new AnnotationConfigWebApplicationContext();
        private final URI uri;

        Servlet(Path dir,SQLiteDataSource db,boolean enabled,boolean hasProjection)throws Exception{
            spring.register(Mvc.class,VisionPluginTasksController.class,LegacyErrors.class);
            spring.getEnvironment().getPropertySources().addFirst(new MapPropertySource("test",Map.of(
                "voglander.vision.plugins.task-planning-enabled",Boolean.toString(enabled))));
            spring.addBeanFactoryPostProcessor(factory->{
                var auth=(AuthService)Proxy.newProxyInstance(AuthService.class.getClassLoader(),new Class<?>[]{AuthService.class},(proxy,method,args)->{
                    if(!method.getName().equals("getUserByToken"))return null;
                    long id=switch((String)args[0]){case "one"->7; case "two"->8;case "read-only"->9;default->0;};
                    if(id==0)return null;
                    var actor=new UserDTO();
                    actor.setId(id);
                    actor.setStatus(1);
                    actor.setPermissions(id==9?List.of(TaskConstant.PERMISSION_QUERY):List.of(TaskConstant.PERMISSION_QUERY,TaskConstant.PERMISSION_CONTROL));
                    return actor;
                });
                var resolver=new AuthenticatedUserResolver(auth);
                factory.registerSingleton("auth",resolver);
                var planner=new VisionPluginTaskPlanning(db,Clock.systemDefaultZone(),"local-test",
                    hasProjection?VisionPluginTaskPlanningSqliteTest.provider():null,(code,version)->Optional.empty());
                factory.registerSingleton("planner",planner);
                // Real legacy controller + authorization. A lightweight JDBC adapter reads its same existing native inventory.
                var nativeInventory=new BizTaskManager(){
                    @Override public BizTaskDTO getByTaskId(String id,BizTaskAccessScopeDTO scope){
                        legacyQueries.incrementAndGet();
                        try(var c=db.getConnection();var p=c.prepareStatement("SELECT task_id FROM tb_biz_task WHERE task_id=?")){
                            p.setString(1,id);
                            try(var r=p.executeQuery()){
                                if(r.next())throw new AssertionError("private plan entered old native inventory");
                                return null;
                            }
                        }catch(SQLException e){throw new IllegalStateException(e);}
                    }
                };
                factory.registerSingleton("legacyTasks",new BusinessTaskController(nativeInventory,null,null,null,null,null,resolver,
                    new BusinessTaskAuthorizationService()));
            });
            tomcat.setBaseDir(Files.createTempDirectory(dir,"tomcat-").toString());
            tomcat.setPort(0);tomcat.getConnector().setProperty("address","127.0.0.1");
            var context=tomcat.addContext("",dir.toString());
            Tomcat.addServlet(context,"mvc",new DispatcherServlet(spring)).setLoadOnStartup(1);
            context.addServletMappingDecoded("/","mvc");
            tomcat.start();
            uri=URI.create("http://127.0.0.1:"+tomcat.getConnector().getLocalPort());
        }
        HttpResponse<String> hit(String route,String token,String key,String body)throws Exception{
            var req=HttpRequest.newBuilder(uri.resolve(route)).timeout(Duration.ofSeconds(5));
            if(token!=null)req.header("Authorization","Bearer "+token);
            if(key!=null)req.header("Idempotency-Key",key);
            if(body!=null)req.header("Content-Type","application/json").POST(HttpRequest.BodyPublishers.ofString(body));
            return HTTP.send(req.build(),HttpResponse.BodyHandlers.ofString());
        }
        @Override public void close()throws Exception{
            try{tomcat.stop();}finally{tomcat.destroy();if(spring.isActive())spring.close();}
        }
    }
}
