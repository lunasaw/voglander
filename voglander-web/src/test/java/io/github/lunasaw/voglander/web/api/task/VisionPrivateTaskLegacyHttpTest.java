package io.github.lunasaw.voglander.web.api.task;

import com.alibaba.fastjson2.JSONObject;
import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.MybatisSqlSessionFactoryBuilder;
import com.baomidou.mybatisplus.core.config.GlobalConfig;
import com.baomidou.mybatisplus.core.toolkit.GlobalConfigUtils;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import io.github.lunasaw.voglander.client.domain.task.TaskCapabilities;
import io.github.lunasaw.voglander.client.domain.task.TaskCreateCommand;
import io.github.lunasaw.voglander.client.service.task.LongTaskHandler;
import io.github.lunasaw.voglander.common.constant.task.TaskConstant;
import io.github.lunasaw.voglander.common.event.BusinessTaskSseEvent;
import io.github.lunasaw.voglander.common.exception.ServiceException;
import io.github.lunasaw.voglander.common.exception.ServiceExceptionEnum;
import io.github.lunasaw.voglander.manager.assembler.BizTaskAssembler;
import io.github.lunasaw.voglander.manager.assembler.BizTaskExecutionAssembler;
import io.github.lunasaw.voglander.manager.domaon.dto.UserDTO;
import io.github.lunasaw.voglander.manager.domaon.dto.task.BizTaskAccessScopeDTO;
import io.github.lunasaw.voglander.manager.manager.BizTaskExecutionManager;
import io.github.lunasaw.voglander.manager.manager.BizTaskManager;
import io.github.lunasaw.voglander.manager.service.AuthService;
import io.github.lunasaw.voglander.manager.service.BizTaskService;
import io.github.lunasaw.voglander.repository.mapper.BizTaskExecutionMapper;
import io.github.lunasaw.voglander.repository.mapper.BizTaskMapper;
import io.github.lunasaw.voglander.service.sse.BusinessTaskSseEventListener;
import io.github.lunasaw.voglander.service.sse.SseEventBus;
import io.github.lunasaw.voglander.service.task.BizTaskCreateService;
import io.github.lunasaw.voglander.service.task.BusinessTaskAuthorizationService;
import io.github.lunasaw.voglander.service.task.LongTaskHandlerRegistry;
import io.github.lunasaw.voglander.service.vision.plugin.events.VisionPluginRuntimeTask;
import io.github.lunasaw.voglander.web.api.auth.AuthenticatedUserResolver;
import io.github.lunasaw.voglander.web.api.task.assembler.BusinessTaskWebAssembler;
import io.github.lunasaw.voglander.web.api.vision.plugin.events.NativeVisionPluginTaskReadAccess;
import io.github.lunasaw.voglander.web.api.vision.plugin.events.VisionPluginEventReadController;
import org.apache.catalina.startup.Tomcat;
import org.apache.ibatis.builder.xml.XMLMapperBuilder;
import org.apache.ibatis.mapping.Environment;
import org.apache.ibatis.session.SqlSessionFactory;
import org.apache.ibatis.transaction.jdbc.JdbcTransactionFactory;
import org.junit.jupiter.api.Test;
import org.sqlite.SQLiteDataSource;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.io.FileSystemResource;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.datasource.init.ScriptUtils;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.context.support.AnnotationConfigWebApplicationContext;
import org.springframework.web.servlet.DispatcherServlet;
import org.springframework.web.servlet.config.annotation.EnableWebMvc;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

final class VisionPrivateTaskLegacyHttpTest {
    private static final String PRIVATE="guarded-task";
    private static final String FOREIGN="foreign-guarded";
    private static final String OLD="existing-custom";
    private static final String READ="/api/v1/vision/plugins/tasks/";
    private static final String TASK="/api/v1/business-tasks/";
    private static final String EXEC="/api/v1/business-task-executions/";
    private static final HttpClient HTTP=HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

    @Test void samePermissionUsersCannotReadOrMutatePrivateTaskThroughLegacyPaths() throws Exception {
        var dir=Files.createTempDirectory("private-task-guard-");
        var db=new SQLiteDataSource();
        db.setUrl("jdbc:sqlite:"+dir.resolve("guard.db"));
        prepare(db);
        try(var web=new Server(dir,db)){
            assertEquals(200,web.hit(READ+PRIVATE+"/events/stream","owner",null).statusCode());
            assertTrue(web.hit(READ+PRIVATE+"/events/stream","owner",null).body().contains("synthetic-hit"));
            assertEquals(403,web.hit(READ+PRIVATE+"/events/stream","peer",null).statusCode());
            assertEquals(403,web.hit(READ+FOREIGN+"/events/stream","owner",null).statusCode());
            assertEquals(401,web.hit(READ+PRIVATE+"/events/stream","invalid",null).statusCode());
            assertEquals(401,web.hit(READ+PRIVATE+"/events/stream",null,null).statusCode());

            for(String actor:List.of("owner","peer")){
                assertEquals(404,web.hit(TASK+PRIVATE,actor,null).statusCode());
                assertEquals(404,web.hit(EXEC+"guarded-execution",actor,null).statusCode());
                var listed=web.hit(TASK+"getPage",actor,"{}");
                assertEquals(200,listed.statusCode());
                assertTrue(listed.body().contains(OLD));
                assertFalse(listed.body().contains(PRIVATE)||listed.body().contains(FOREIGN)||listed.body().contains("historical-padded-type"));
                var executions=web.hit(EXEC+"getPage",actor,"{}");
                assertEquals(200,executions.statusCode());
                assertTrue(executions.body().contains("old-execution"));
                assertFalse(executions.body().contains("guarded-execution"));
                assertTrue(web.hit(TASK+"statistics",actor,null).body().contains("\"runningCount\":1"));
                assertEquals(403,web.hit(TASK+"getPage",actor,"{\"taskType\":\"vision_plugin\"}").statusCode());
                assertEquals(404,web.hit(TASK+PRIVATE+":cancel",actor,"{\"expectedVersion\":0}").statusCode());
                assertEquals(404,web.hit(TASK+PRIVATE+":retry",actor,"{\"executionId\":\"guarded-execution\",\"idempotencyKey\":\"fake\"}").statusCode());
                assertEquals(200,web.hit(TASK+OLD,actor,null).statusCode());
            }
            web.ownerPermitted.set(false);
            assertEquals(403,web.hit(READ+PRIVATE+"/events/stream","owner",null).statusCode());
            assertEquals(403,web.hit(TASK+OLD,"owner",null).statusCode());
            try(var c=db.getConnection();var st=c.createStatement();var r=st.executeQuery(
                "SELECT state,version FROM tb_biz_task WHERE task_id='guarded-task'")){
                assertTrue(r.next());
                assertEquals("RUNNING",r.getString(1));
                assertEquals(0,r.getInt(2));
            }
        }
    }

    @Test void legacyCreateRetryAndSseDoNotAllowTheReservedType() {
        var creation=new BizTaskCreateService(null,null);
        var forged=new TaskCreateCommand(" vision_plugin ","mock",null,"ONCE",null,null,null,new JSONObject(),
            1,null,null,null,"USER","7","site-guard","pretend",1);
        var expected=ServiceExceptionEnum.TASK_PERMISSION_DENIED.getCode();
        assertEquals(expected,assertThrows(ServiceException.class,()->creation.create(forged)).getCode());
        assertEquals(expected,assertThrows(ServiceException.class,()->creation.findAcceptedReplay(forged)).getCode());
        var original=new io.github.lunasaw.voglander.manager.domaon.dto.task.BizTaskDTO();
        original.setTaskType("VISION_PLUGIN");
        assertEquals(expected,assertThrows(ServiceException.class,()->creation.manualRetry(original,null,"clone",BizTaskAccessScopeDTO.global())).getCode());
        var published=new AtomicInteger();
        SseEventBus bus=(SseEventBus)Proxy.newProxyInstance(SseEventBus.class.getClassLoader(),new Class<?>[]{SseEventBus.class},
            (p,m,a)->{if(m.getName().equals("publish"))published.incrementAndGet();return null;});
        var listener=new BusinessTaskSseEventListener(bus);
        var event=new BusinessTaskSseEvent();
        event.setTopic(TaskConstant.SSE_TASK_STATE);
        event.setTaskType("VISION_PLUGIN");
        listener.onCommitted(event);
        assertEquals(0,published.get());
        event.setTaskType("CUSTOM_OLD_TYPE");
        listener.onCommitted(event);
        assertEquals(1,published.get());
    }

    private static void prepare(SQLiteDataSource db) throws Exception {
        try(var c=db.getConnection();var st=c.createStatement()){
            for(String file:List.of("voglander-sqlite.sql","migration/sqlite/1.0.27-vision-plugin-events.sql",
                "migration/sqlite/1.0.31-vision-plugin-native-task.sql")) {
                ScriptUtils.executeSqlScript(c,new FileSystemResource(Path.of("../sql",file)));
            }
            st.execute("""
                INSERT INTO tb_biz_task(task_id,task_type,task_name,task_mode,state,payload,payload_version,owner_type,owner_id,organization_id)
                VALUES ('guarded-task','VISION_PLUGIN','safe fixture','ONCE','RUNNING','{}',1,'USER','7','site-guard'),
                       ('foreign-guarded','VISION_PLUGIN','foreign fixture','ONCE','SCHEDULED','{}',1,'USER','7','foreign'),
                       ('existing-custom','CUSTOM_OLD_TYPE','preserved custom','ONCE','RUNNING','{}',1,'USER','7','other'),
                       ('historical-padded-type',' vision_plugin ','historical protected','ONCE','SCHEDULED','{}',1,'USER','7','site-guard')
                """);
            // The current schema is NOT NULL. Prove the same predicate preserves old nullable rows if imported.
            try(var nullable = st.executeQuery("""
                SELECT COUNT(*) FROM (SELECT NULL AS task_type UNION ALL SELECT 'CUSTOM_OLD_TYPE'
                    UNION ALL SELECT ' vision_plugin ') x
                WHERE (task_type IS NULL OR UPPER(TRIM(task_type)) <> 'VISION_PLUGIN')
                """)) { assertTrue(nullable.next()); assertEquals(2,nullable.getInt(1)); }
            st.execute("""
                INSERT INTO tb_biz_task_execution(execution_id,task_id,planned_at,state,attempt_count,max_attempts)
                VALUES ('guarded-execution','guarded-task','2026-12-08T05:00:00','RUNNING',1,1),
                       ('old-execution','existing-custom','2026-12-08T05:00:00','RUNNING',1,1)
                """);
            try(var p=c.prepareStatement("UPDATE tb_biz_task_execution SET claim_token=?,lease_until=? WHERE execution_id='guarded-execution'")){
                p.setString(1,"safe-test-claim-token-7");p.setObject(2,LocalDateTime.now().plusMinutes(2));p.executeUpdate();
            }
        }
        var runtime=new VisionPluginRuntimeTask(db,Clock.systemDefaultZone(),"site-guard",(site,id,v,p,d)->
            Optional.of(new VisionPluginRuntimeTask.PublishedProfile(id,v,"a".repeat(64),p,d,"CPU")));
        runtime.bind(7,PRIVATE,"safe.fixture","1.0.0","cpu","fixture.presence");
        var foreign = new VisionPluginRuntimeTask(db,Clock.systemDefaultZone(),"foreign",(site,id,v,p,d)->
            Optional.of(new VisionPluginRuntimeTask.PublishedProfile(id,v,"a".repeat(64),p,d,"CPU")));
        foreign.bind(7,FOREIGN,"safe.fixture","1.0.0","cpu","fixture.presence");
        assertTrue(foreign.mayRead(7,FOREIGN));
        var body="""
          {"specversion":"1.0","id":"synthetic-hit","type":"voglander.vision.detected.v1",
            "source":"urn:voglander:execution:guarded-execution","time":"2026-12-08T05:00:00Z",
            "data":{"detectionType":"fixture.presence","confidence":1}}
          """;
        runtime.append(new VisionPluginRuntimeTask.Claim(PRIVATE,"guarded-execution",1,"safe-test-claim-token-7"),
            body.getBytes(StandardCharsets.UTF_8));
    }

    @Configuration @EnableWebMvc static class Mvc {}
    @RestControllerAdvice(assignableTypes=BusinessTaskController.class)
    static class LegacyErrors {
        @ExceptionHandler(ServiceException.class)
        ResponseEntity<Void> status(ServiceException e){
            return ResponseEntity.status(e.getCode()==ServiceExceptionEnum.TASK_PERMISSION_DENIED.getCode()?403:404).build();
        }
    }

    private static SqlSessionFactory sqlFactory(SQLiteDataSource db)throws Exception{
        var config=new MybatisConfiguration();
        config.setEnvironment(new Environment("guard",new JdbcTransactionFactory(),db));
        config.setMapUnderscoreToCamelCase(true);
        GlobalConfigUtils.setGlobalConfig(config,new GlobalConfig().setDbConfig(new GlobalConfig.DbConfig()));
        config.addMapper(BizTaskMapper.class);
        Path source=Path.of("../voglander-repository/src/main/resources/mapper/BizTaskExecutionMapper.xml");
        try(var xml=Files.newInputStream(source)){
            new XMLMapperBuilder(xml,config,"scoped-execution.xml",config.getSqlFragments()).parse();
        }
        return new MybatisSqlSessionFactoryBuilder().build(config);
    }

    private static void inject(Object bean,String field,Object value){
        try{var f=bean.getClass().getDeclaredField(field);f.setAccessible(true);f.set(bean,value);}
        catch(ReflectiveOperationException failure){throw new AssertionError(failure);}
    }

    private static Object call(Object obj,java.lang.reflect.Method method,Object[] args)throws Throwable{
        try{return method.invoke(obj,args);}catch(InvocationTargetException e){throw e.getCause();}
    }

    private static final class Server implements AutoCloseable {
        final AtomicBoolean ownerPermitted=new AtomicBoolean(true);
        private final Tomcat tomcat=new Tomcat();
        private final AnnotationConfigWebApplicationContext spring=new AnnotationConfigWebApplicationContext();
        private final URI uri;
        @SuppressWarnings({"unchecked","rawtypes"})
        Server(Path dir,SQLiteDataSource db)throws Exception{
            var sql=sqlFactory(db);
            spring.register(Mvc.class,VisionPluginEventReadController.class,NativeVisionPluginTaskReadAccess.class,LegacyErrors.class);
            spring.getEnvironment().getPropertySources().addFirst(new MapPropertySource("test",Map.of(
                "voglander.vision.plugins.event-read-enabled","true","voglander.vision.plugins.native-runtime-binding-enabled","true",
                "voglander.vision-plugins.site-key","site-guard")));
            spring.addBeanFactoryPostProcessor(factory->{
                factory.registerSingleton("db",db);
                var auth=(AuthService)Proxy.newProxyInstance(AuthService.class.getClassLoader(),new Class<?>[]{AuthService.class},(p,m,a)->{
                    if(!m.getName().equals("getUserByToken"))return null;
                    long id=switch((String)a[0]){case "owner"->7;case "peer"->8;default->0;};
                    if(id==0)return null;
                    var actor=new UserDTO();
                    actor.setId(id);actor.setStatus(1);
                    actor.setPermissions(id==7&&!ownerPermitted.get()?List.of():
                        List.of(TaskConstant.PERMISSION_QUERY,TaskConstant.PERMISSION_CONTROL,io.github.lunasaw.voglander.common.constant.image.ImageConstant.PERMISSION_COLLECTION_CONTROL));
                    return actor;
                });
                var authResolver=new AuthenticatedUserResolver(auth);
                factory.registerSingleton("auth",authResolver);
                // Production managers and MyBatis mappers; the proxy only supplies per-call SQL sessions.
                var tasks=new BizTaskManager();
                inject(tasks,"bizTaskAssembler",new BizTaskAssembler());
                var store=(BizTaskService)Proxy.newProxyInstance(BizTaskService.class.getClassLoader(),new Class<?>[]{BizTaskService.class},(p,m,a)->{
                    try(var session=sql.openSession()){
                        var mapper=session.getMapper(BizTaskMapper.class);
                        return switch(m.getName()){
                            case "getOne"->mapper.selectOne((com.baomidou.mybatisplus.core.conditions.Wrapper)a[0]);
                            case "count"->mapper.selectCount((com.baomidou.mybatisplus.core.conditions.Wrapper)a[0]);
                            case "page"->mapper.selectPage((Page)a[0],(com.baomidou.mybatisplus.core.conditions.Wrapper)a[1]);
                            default->throw new AssertionError("unexpected legacy mutation: "+m.getName());
                        };
                    }
                });
                inject(tasks,"bizTaskService",store);
                var executions=new BizTaskExecutionManager();
                inject(executions,"bizTaskExecutionAssembler",new BizTaskExecutionAssembler());
                var mapper=(BizTaskExecutionMapper)Proxy.newProxyInstance(BizTaskExecutionMapper.class.getClassLoader(),
                    new Class<?>[]{BizTaskExecutionMapper.class},(p,m,a)->{
                        try(var session=sql.openSession()){return call(session.getMapper(BizTaskExecutionMapper.class),m,a);}
                    });
                inject(executions,"bizTaskExecutionMapper",mapper);
                LongTaskHandler custom=(LongTaskHandler)Proxy.newProxyInstance(LongTaskHandler.class.getClassLoader(),
                    new Class<?>[]{LongTaskHandler.class},(p,m,a)->switch(m.getName()){
                        case "taskType"->"CUSTOM_OLD_TYPE";case "payloadVersion"->1;case "capabilities"->TaskCapabilities.none();default->null;
                    });
                var handlers=new LongTaskHandlerRegistry(List.of(custom));
                factory.registerSingleton("legacyTasks",new BusinessTaskController(tasks,executions,null,handlers,new BusinessTaskWebAssembler(),
                    new BizTaskCreateService(handlers,tasks),authResolver,new BusinessTaskAuthorizationService()));
            });
            tomcat.setBaseDir(Files.createTempDirectory(dir,"tomcat-").toString());
            tomcat.setPort(0);tomcat.getConnector().setProperty("address","127.0.0.1");
            var context=tomcat.addContext("",dir.toString());
            Tomcat.addServlet(context,"mvc",new DispatcherServlet(spring)).setLoadOnStartup(1);
            context.addServletMappingDecoded("/","mvc");tomcat.start();
            uri=URI.create("http://127.0.0.1:"+tomcat.getConnector().getLocalPort());
        }
        HttpResponse<String> hit(String route,String token,String body)throws Exception{
            var req=HttpRequest.newBuilder(uri.resolve(route)).timeout(Duration.ofSeconds(5));
            if(token!=null)req.header("Authorization","Bearer "+token);
            if(body!=null)req.header("Content-Type","application/json").POST(HttpRequest.BodyPublishers.ofString(body));
            return HTTP.send(req.build(),HttpResponse.BodyHandlers.ofString());
        }
        @Override public void close()throws Exception{
            try{tomcat.stop();}finally{tomcat.destroy();if(spring.isActive())spring.close();}
        }
    }
}
