package io.github.lunasaw.voglander.web.api.vision.plugin.events;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.lunasaw.voglander.manager.domaon.dto.UserDTO;
import io.github.lunasaw.voglander.common.constant.task.TaskConstant;
import io.github.lunasaw.voglander.manager.service.AuthService;
import io.github.lunasaw.voglander.service.vision.plugin.events.VisionClipEvidence;
import io.github.lunasaw.voglander.service.vision.plugin.events.VisionPluginEventCore;
import io.github.lunasaw.voglander.service.vision.plugin.events.VisionPluginRuntimeTask;
import io.github.lunasaw.voglander.web.api.auth.AuthenticatedUserResolver;
import org.apache.catalina.startup.Tomcat;
import org.junit.jupiter.api.Test;
import org.sqlite.SQLiteDataSource;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.MapPropertySource;
import org.springframework.jdbc.datasource.init.ScriptUtils;
import org.springframework.core.io.FileSystemResource;
import org.springframework.web.context.support.AnnotationConfigWebApplicationContext;
import org.springframework.web.servlet.DispatcherServlet;
import org.springframework.web.servlet.config.annotation.EnableWebMvc;

import java.io.ByteArrayInputStream;
import java.lang.reflect.Proxy;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.Map;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import static org.junit.jupiter.api.Assertions.*;

final class VisionClipEvidenceHttpTest {
    private static final String SITE="site-a", TASK="task-a", EVENT="synthetic-hit";
    private static final Instant START=Instant.parse("2026-12-08T05:00:00Z");
    private static final ObjectMapper JSON=new ObjectMapper();
    private static final HttpClient HTTP=HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

    @Test void ownerOnlyVerifiedBodyAndRetargetExpiryRevocation() throws Exception {
        var dir=Files.createTempDirectory("clip-scope-");
        var ds=new SQLiteDataSource();
        ds.setUrl("jdbc:sqlite:"+dir.resolve("scope.db"));
        try(var c=ds.getConnection();var st=c.createStatement()){
            for(String file:List.of("voglander-sqlite.sql","migration/sqlite/1.0.27-vision-plugin-events.sql",
                "migration/sqlite/1.0.31-vision-plugin-native-task.sql")){
                ScriptUtils.executeSqlScript(c,new FileSystemResource(Path.of("../sql",file)));
            }
            st.execute("""
                INSERT INTO tb_biz_task(task_id,task_type,task_name,task_mode,state,payload,payload_version,owner_type,owner_id,organization_id)
                VALUES ('task-a','VISION_PLUGIN','safe fixture','ONCE','RUNNING','{}',1,'USER','7','site-a'),
                       ('foreign-task','VISION_PLUGIN','foreign fixture','ONCE','RUNNING','{}',1,'USER','7','site-b')
                """);
        }
        var published=new VisionPluginRuntimeTask.PublishedProfile("safe.fixture","1.0.0","a".repeat(64),"cpu","fixture.shape","CPU");
        new VisionPluginRuntimeTask(ds,Clock.systemDefaultZone(),SITE,(site,plugin,version,profile,detector)->Optional.of(published))
            .bind(7,TASK,"safe.fixture","1.0.0","cpu","fixture.shape");
        new VisionPluginRuntimeTask(ds,Clock.systemDefaultZone(),"site-b",(site,plugin,version,profile,detector)->Optional.of(published))
            .bind(7,"foreign-task","safe.fixture","1.0.0","cpu","fixture.shape");
        var own=insert(ds,SITE,TASK,"execution-a",EVENT);
        var other=insert(ds,SITE,"task-b","execution-b",EVENT);
        var foreign=insert(ds,"site-b",TASK,"execution-c",EVENT);
        String file=System.getenv("VOG_SYNTHETIC_MEDIA_MP4");
        byte[] content=file==null ? HexFormat.of().parseHex("000000146674797069736f6d0000000069736f6d") : Files.readAllBytes(Path.of(file));
        var provider=new Provider(content);
        try(var server=new Server(dir,ds,provider,true)){
            var route=route(own.cursor());
            assertEquals(401,server.get(route,null,null).statusCode());
            assertEquals(403,server.get(route,"peer",null).statusCode());
            assertEquals(404,server.get(route(other.cursor()),"owner",null).statusCode());
            assertEquals(404,server.get(route(foreign.cursor()),"owner",null).statusCode());
            assertEquals(404,server.get(route,"owner",null).statusCode());
            assertEquals(403,server.get("/api/v1/vision/plugins/tasks/foreign-task/events/evidence-capability","owner",null).statusCode());
            assertEquals(0,provider.opens.get());
            provider.value.set(binding(own.cursor(),provider.hash,VisionClipEvidence.MAX_CLIP_BYTES+1,System.currentTimeMillis()+45_000));
            assertEquals(404,server.get(route,"owner",null).statusCode());
            provider.value.set(new VisionClipEvidence.Binding(SITE,TASK,"execution-a",EVENT,own.cursor(),"private-object",
                provider.hash,"video/mp4",content.length,START.toEpochMilli()-1,2300,4400,System.currentTimeMillis()+45_000));
            assertEquals(404,server.get(route,"owner",null).statusCode());
            assertEquals(0,provider.opens.get());
            provider.value.set(binding(own.cursor(),provider.hash,content.length,System.currentTimeMillis()+45_000));
            var issued=server.get(route,"owner",null);
            assertEquals(200,issued.statusCode());
            assertEquals("no-store",issued.headers().firstValue("Cache-Control").orElseThrow());
            var grant=JSON.readTree(issued.body());
            assertEquals(TASK,grant.path("taskId").asText());
            assertEquals(EVENT,grant.path("eventId").asText());
            assertEquals(2300,grant.path("offsetMs").asInt());
            assertEquals(4400,grant.path("durationMs").asInt());
            assertEquals(START.toEpochMilli(),grant.path("recordingStartMs").asLong());
            String clip=grant.path("mediaPath").asText();
            assertTrue(clip.startsWith(route+"/clip/") && !clip.contains("?") && !clip.contains("private-object"));
            assertEquals(403,server.get(clip,"peer",null).statusCode());
            assertEquals(416,server.get(clip,"owner","bytes=0-20").statusCode());
            assertEquals(0,provider.opens.get());
            var read=server.get(clip,"owner",null);
            assertEquals(200,read.statusCode());
            assertEquals(content.length,read.headers().firstValueAsLong("Content-Length").orElseThrow());
            assertEquals("video/mp4",read.headers().firstValue("Content-Type").orElseThrow());
            assertEquals("nosniff",read.headers().firstValue("X-Content-Type-Options").orElseThrow());
            assertEquals("no-store",read.headers().firstValue("Cache-Control").orElseThrow());
            assertArrayEquals(content,read.body());
            assertFalse(read.headers().firstValue("Location").isPresent());
            assertEquals(1,provider.opens.get());

            provider.value.set(binding(own.cursor(),provider.hash,content.length,System.currentTimeMillis()-1));
            assertEquals(404,server.get(route,"owner",null).statusCode());
            assertEquals(404,server.get(clip,"owner",null).statusCode());
            assertEquals(1,provider.opens.get());

            provider.value.set(binding(own.cursor(),provider.hash,content.length,System.currentTimeMillis()+50_000));
            String renewed=JSON.readTree(server.get(route,"owner",null).body()).path("mediaPath").asText();
            assertNotEquals(clip,renewed);
            assertEquals(404,server.get(clip,"owner",null).statusCode());
            provider.onOpen=() -> server.allowed.set(false);
            var revoked=server.get(renewed,"owner",null);
            assertEquals(403,revoked.statusCode());
            assertEquals(0,revoked.body().length);
            assertEquals(2,provider.opens.get());
            server.allowed.set(true);
            provider.onOpen=() -> provider.value.set(binding(own.cursor(),provider.hash,content.length,System.currentTimeMillis()-1));
            assertEquals(404,server.get(renewed,"owner",null).statusCode());
            assertEquals(3,provider.opens.get());
            provider.onOpen=() -> {};
            provider.value.set(binding(own.cursor(),"b".repeat(64),content.length,System.currentTimeMillis()+45_000));
            String wrong=JSON.readTree(server.get(route,"owner",null).body()).path("mediaPath").asText();
            assertEquals(404,server.get(wrong,"owner",null).statusCode());
            assertEquals(4,provider.opens.get());
        }
        try(var noProvider=new Server(dir,ds,null,true)){
            assertEquals(404,noProvider.get(route(own.cursor()),"owner",null).statusCode());
            var capability=JSON.readTree(noProvider.get("/api/v1/vision/plugins/tasks/task-a/events/evidence-capability","owner",null).body());
            assertFalse(capability.path("available").asBoolean());
            assertEquals("ARCHIVE_SOURCE_UNAVAILABLE",capability.path("reason").asText());
        }
        try(var disabled=new Server(dir,ds,provider,false)){
            assertEquals(404,disabled.get(route(own.cursor()),"owner",null).statusCode());
        }
    }

    private static String route(long cursor){return "/api/v1/vision/plugins/tasks/"+TASK+"/events/"+cursor+"/evidence";}

    private static VisionPluginEventCore.Receipt insert(SQLiteDataSource ds,String site,String task,String execution,String event)throws Exception{
        var events=new VisionPluginEventCore(ds,Clock.systemUTC());
        var scope=new VisionPluginEventCore.Binding(site,task,execution,"fixture.shape",1);
        events.open(scope,System.currentTimeMillis()+60_000);
        var body="""
            {"specversion":"1.0","type":"voglander.vision.detected.v1","id":"%s",
             "source":"urn:voglander:execution:%s","time":"2026-12-08T05:00:02.300Z","data":{"detectionType":"fixture.shape","confidence":1}}
            """.formatted(event,execution);
        return events.append(scope,body.getBytes(StandardCharsets.UTF_8));
    }

    private static VisionClipEvidence.Binding binding(long cursor,String sha,int bytes,long expires){
        return new VisionClipEvidence.Binding(SITE,TASK,"execution-a",EVENT,cursor,"private-object",sha,"video/mp4",
            bytes,START.toEpochMilli(),2300,4400,expires);
    }

    private static final class Provider implements VisionClipEvidence.ArchiveProvider {
        final AtomicInteger opens=new AtomicInteger();
        final AtomicReference<VisionClipEvidence.Binding> value=new AtomicReference<>();
        final byte[] content;
        final String hash;
        Runnable onOpen=()->{};
        Provider(byte[] content)throws Exception{
            this.content=content;this.hash=HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(content));
        }
        @Override public Optional<VisionClipEvidence.Binding> resolve(VisionClipEvidence.Event evt){return Optional.ofNullable(value.get());}
        @Override public ByteArrayInputStream open(VisionClipEvidence.Binding selected){
            opens.incrementAndGet();onOpen.run();return new ByteArrayInputStream(content);
        }
    }

    @Configuration @EnableWebMvc static class Mvc {}
    static final class Server implements AutoCloseable {
        final AtomicBoolean allowed=new AtomicBoolean(true);
        private final Tomcat tomcat=new Tomcat();
        private final AnnotationConfigWebApplicationContext spring=new AnnotationConfigWebApplicationContext();
        private final URI uri;
        Server(Path dir,SQLiteDataSource ds,VisionClipEvidence.ArchiveProvider provider, boolean enabled)throws Exception{
            spring.register(Mvc.class,VisionClipEvidenceController.class,NativeVisionPluginTaskReadAccess.class);
            spring.getEnvironment().getPropertySources().addFirst(new MapPropertySource("test",Map.of(
                "voglander.vision.plugins.evidence-read-enabled",Boolean.toString(enabled),
                "voglander.vision.plugins.native-runtime-binding-enabled","true","voglander.vision-plugins.site-key",SITE)));
            spring.addBeanFactoryPostProcessor(factory->{
                factory.registerSingleton("database",ds);
                var auth=(AuthService)Proxy.newProxyInstance(AuthService.class.getClassLoader(),new Class<?>[]{AuthService.class},(p,m,a)->{
                    if(!m.getName().equals("getUserByToken"))return null;
                    long id=switch ((String)a[0]){case "owner"->7;case "peer"->8;default->0;};
                    if(id==0)return null;
                    var user=new UserDTO();user.setId(id);user.setStatus(1);
                    user.setPermissions(id==7&&!allowed.get()?List.of():List.of(TaskConstant.PERMISSION_QUERY,TaskConstant.PERMISSION_CONTROL));
                    return user;
                });
                factory.registerSingleton("auth",new AuthenticatedUserResolver(auth));
                if(provider!=null)factory.registerSingleton("archive",provider);
            });
            tomcat.setBaseDir(Files.createTempDirectory(dir,"tomcat-").toString());
            tomcat.setPort(0);tomcat.getConnector().setProperty("address","127.0.0.1");
            var context=tomcat.addContext("",dir.toString());
            Tomcat.addServlet(context,"mvc",new DispatcherServlet(spring)).setLoadOnStartup(1);
            context.addServletMappingDecoded("/","mvc");tomcat.start();
            uri=URI.create("http://127.0.0.1:"+tomcat.getConnector().getLocalPort());
        }
        HttpResponse<byte[]> get(String path,String token,String range)throws Exception{
            var r=HttpRequest.newBuilder(uri.resolve(path)).timeout(Duration.ofSeconds(5));
            if(token!=null)r.header("Authorization","Bearer "+token);
            if(range!=null)r.header("Range",range);
            return HTTP.send(r.build(),HttpResponse.BodyHandlers.ofByteArray());
        }
        @Override public void close()throws Exception{
            try{tomcat.stop();}finally{tomcat.destroy();if(spring.isActive())spring.close();}
        }
    }
}
