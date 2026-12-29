package io.github.lunasaw.voglander.web.api.business.sample;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.google.common.jimfs.Feature;
import com.google.common.jimfs.Jimfs;
import io.github.lunasaw.voglander.manager.domaon.dto.UserDTO;
import io.github.lunasaw.voglander.manager.service.AuthService;
import java.io.IOException;
import java.lang.reflect.Proxy;
import java.net.URI;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.*;
import java.util.*;
import org.apache.catalina.startup.Tomcat;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.sqlite.SQLiteDataSource;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.context.support.AnnotationConfigWebApplicationContext;
import org.springframework.web.servlet.DispatcherServlet;
import org.springframework.web.servlet.config.annotation.EnableWebMvc;

import static org.junit.jupiter.api.Assertions.*;

final class SignedHistoryHttpTest {
    static final ObjectMapper JSON = new ObjectMapper();
    static final String INDEX = "1".repeat(64);
    @TempDir Path temp;
    private FileSystem memory;
    private Path receipts;

    @Configuration @EnableWebMvc static class Mvc {}

    @BeforeEach void selectReceiptDirectory() throws IOException {
        temp = temp.toRealPath();
        try (var root = Files.newDirectoryStream(temp.getRoot())) {
            if (root instanceof SecureDirectoryStream<?>) {
                receipts = temp;
                return;
            }
        }
        // Tomcat and SQLite still use the real temporary directory.
        memory = Jimfs.newFileSystem(com.google.common.jimfs.Configuration.unix());
        receipts = Files.createDirectory(memory.getPath("/receipts"));
        try (var root = Files.newDirectoryStream(receipts.getRoot())) {
            assertInstanceOf(SecureDirectoryStream.class, root);
        }
    }

    @AfterEach void closeReceiptDirectory() throws IOException {
        if (memory != null) memory.close();
    }

    @Test void currentAdminRouteShowsSignedReadonlySummaryWithoutMutatingSqlite() throws Exception {
        var db = new SQLiteDataSource();
        Path file = temp.resolve("sample-test.db");
        db.setUrl("jdbc:sqlite:"+file);
        try(var c=db.getConnection();var s=c.createStatement()){
            s.executeUpdate("CREATE TABLE actor (token TEXT PRIMARY KEY, id INTEGER, enabled INTEGER)");
            s.executeUpdate("INSERT INTO actor VALUES ('admin',1,1),('operator',2,1),('disabled',1,0)");
            s.executeUpdate("CREATE TABLE tasks (id TEXT);");
            s.executeUpdate("CREATE TABLE events (id TEXT);");
            s.executeUpdate("CREATE TABLE statistics (count INTEGER);");
            s.executeUpdate("INSERT INTO statistics VALUES (17)");
        }
        byte[] before = Files.readAllBytes(file);
        AuthService auth = (AuthService)Proxy.newProxyInstance(AuthService.class.getClassLoader(),
            new Class<?>[]{AuthService.class}, (proxy,method,args)->{
                if(!method.getName().equals("getUserByToken")) throw new AssertionError(method.getName());
                try(var c=db.getConnection();var p=c.prepareStatement("SELECT id,enabled FROM actor WHERE token=?")){
                    p.setString(1,(String)args[0]);
                    try(var r=p.executeQuery()){
                        if(!r.next()) return null;
                        var u=new UserDTO();
                        u.setId(r.getLong(1));u.setStatus(r.getInt(2));return u;
                    }
                }
            });
        var pair = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        Path input = Files.createDirectory(receipts.resolve("trusted"));
        byte[] valid = payload(false);
        write(input,pair.getPrivate(),valid);
        var source = source(input,pair.getPublic(),valid,7,INDEX);
        try(var app = new Web(temp,auth,source)){
            for(String token:new String[]{null,"operator","disabled","unknown"}){
                var denied=app.hit(token,"GET");
                assertEquals(403,denied.statusCode());
                assertFalse(denied.body().contains("历史合成"));
            }
            var initial=app.hit("admin","GET");
            var data=JSON.readTree(initial.body()).path("data");
            assertEquals(200,initial.statusCode());
            assertEquals("no-store",initial.headers().firstValue("Cache-Control").orElse(""));
            assertEquals("STARTUP_SAMPLE",data.path("source").asText());
            assertEquals(12,data.path("items").size());
            assertEquals("sample-media-a",data.path("items").get(0).path("id").asText());
            assertEquals(List.of("startup-historical-vision-face-offline", "startup-historical-vision-face-online",
                "startup-historical-vision-person-offline", "startup-historical-vision-person-online"),
                data.path("items").findValuesAsText("id").subList(8, 12));
            assertEquals("缺少历史素材",data.path("items").get(9).path("exampleValue").asText());
            assertTrue(initial.body().contains("历史合成")&&initial.body().contains("缺少历史素材")&&initial.body().contains("未启用"));
            assertFalse(initial.body().contains(INDEX)||initial.body().contains("http://")||initial.body().contains("summary.json"));
            assertEquals(405,app.hit("admin","POST").statusCode());
            byte[] bad=valid.clone();bad[bad.length-2]^=1;
            Files.write(input.resolve("summary.json"),bad);
            assertEquals(8,JSON.readTree(app.hit("admin","GET").body()).path("data").path("items").size());
            write(input,pair.getPrivate(),valid);
            Files.delete(input.resolve("summary.ed25519"));
            assertEquals(8,JSON.readTree(app.hit("admin","GET").body()).path("data").path("items").size());
        }
        try (var untouched = new Web(temp,auth,null)) {
            var resp=untouched.hit("admin","GET");
            assertEquals(200,resp.statusCode());
            assertEquals(8,JSON.readTree(resp.body()).path("data").path("items").size());
        }
        assertArrayEquals(before,Files.readAllBytes(file));
    }

    @Test void defaultOffMalformedSignedPayloadAndUntrustedMountAreFailClosed() throws Exception {
        var pair = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        Path input = Files.createDirectory(receipts.resolve("trusted"));
        byte[] valid = payload(false);
        write(input,pair.getPrivate(),valid);
        assertEquals(4,source(input,pair.getPublic(),valid,7,INDEX).rows().size());
        assertTrue(StartupHistoricalVisionSummary.disabled().rows().isEmpty());
        assertTrue(new StartupHistoricalVisionSummary(input,p->false,true,key(pair.getPublic()),sha(valid),INDEX,7).rows().isEmpty());
        assertTrue(source(input,pair.getPublic(),valid,8,INDEX).rows().isEmpty());
        assertTrue(source(input,pair.getPublic(),valid,7,"2".repeat(64)).rows().isEmpty());
        assertTrue(source(input,KeyPairGenerator.getInstance("Ed25519").generateKeyPair().getPublic(),valid,7,INDEX).rows().isEmpty());
        byte[] hostRef = payload(true);
        write(input,pair.getPrivate(),hostRef);
        assertTrue(source(input,pair.getPublic(),hostRef,7,INDEX).rows().isEmpty());
        byte[] duplicate = new String(valid,StandardCharsets.UTF_8)
            .replace("\"schema\":1","\"schema\":1,\"schema\":1").getBytes(StandardCharsets.UTF_8);
        write(input,pair.getPrivate(),duplicate);
        assertTrue(source(input,pair.getPublic(),duplicate,7,INDEX).rows().isEmpty());
        write(input,pair.getPrivate(),valid);
        var moved=Files.move(input.resolve("summary.json"),receipts.resolve("outside"));
        Files.createSymbolicLink(input.resolve("summary.json"),moved);
        assertTrue(source(input,pair.getPublic(),valid,7,INDEX).rows().isEmpty());
    }

    @Test void validSignatureCannotAuthorizeAnInsecureDirectoryProvider() throws Exception {
        var pair = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        byte[] valid = payload(false);
        var plain = com.google.common.jimfs.Configuration.unix().toBuilder()
            .setSupportedFeatures(Feature.SYMBOLIC_LINKS).build();
        try (var fs = Jimfs.newFileSystem(plain); var root = Files.newDirectoryStream(fs.getPath("/"))) {
            assertFalse(root instanceof SecureDirectoryStream<?>);
            var input = Files.createDirectory(fs.getPath("/trusted"));
            write(input, pair.getPrivate(), valid);
            assertArrayEquals(valid, Files.readAllBytes(input.resolve("summary.json")));
            assertTrue(source(input, pair.getPublic(), valid, 7, INDEX).rows().isEmpty());
        }
    }

    @Test void rejectsIntermediateDirectorySymlinkEvenWithValidSignedFiles() throws Exception {
        var pair = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        byte[] valid = payload(false);
        var parent = Files.createDirectory(receipts.resolve("real"));
        var input = Files.createDirectory(parent.resolve("trusted"));
        write(input, pair.getPrivate(), valid);
        var alias = Files.createSymbolicLink(receipts.resolve("alias"), parent).resolve("trusted");
        assertTrue(Files.isSameFile(input, alias));
        assertEquals(4, source(input, pair.getPublic(), valid, 7, INDEX).rows().size());
        assertTrue(source(alias, pair.getPublic(), valid, 7, INDEX).rows().isEmpty());
    }

    static byte[] payload(boolean pathField){
        String rows = """
            {"id":"startup-historical-vision-face-offline","status":"AVAILABLE"},
            {"id":"startup-historical-vision-face-online","status":"ABSENT"},
            {"id":"startup-historical-vision-person-offline","status":"AVAILABLE"},
            {"id":"startup-historical-vision-person-online","status":"AVAILABLE"}
            """;
        String extra=pathField?",\"path\":\"file:///not-exposed\"":"";
        return ("{\"schema\":1,\"purpose\":\"historical-synthetic-only\",\"epoch\":7,\"catalogSha256\":\""+INDEX+
            "\",\"reportSha256\":\"ca08db26290c399dd1d378a27f1f3cb2a15908e31c478ef3720bf9e69ac5515f\",\"rows\":["+rows+"]"+extra+"}")
            .getBytes(StandardCharsets.UTF_8);
    }

    static StartupHistoricalVisionSummary source(Path p,PublicKey k,byte[] b,long epoch,String catalog) throws Exception{
        // Test-only seam models a deployment read-only mount without privileged mount operations.
        return new StartupHistoricalVisionSummary(p,x->true,true,key(k),sha(b),catalog,epoch);
    }
    static String key(PublicKey k){return Base64.getEncoder().encodeToString(k.getEncoded());}
    static String sha(byte[] bytes) throws Exception {return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));}
    static void write(Path p,PrivateKey k,byte[] bytes) throws Exception{
        var sig=Signature.getInstance("Ed25519");sig.initSign(k);sig.update(bytes);
        Files.write(p.resolve("summary.json"),bytes);
        Files.write(p.resolve("summary.ed25519"),sig.sign());
    }

    private static final class Web implements AutoCloseable {
        final Tomcat server=new Tomcat();
        final URI uri;
        final AnnotationConfigWebApplicationContext spring=new AnnotationConfigWebApplicationContext();
        Web(Path dir,AuthService auth,StartupHistoricalVisionSummary source) throws Exception{
            spring.register(Mvc.class,StartupSamplesController.class);
            if(source==null)spring.register(StartupHistoricalVisionSummary.class);
            spring.addBeanFactoryPostProcessor(f->{
                f.registerSingleton("auth",auth);
                if(source!=null)f.registerSingleton("history",source);
            });
            server.setBaseDir(Files.createTempDirectory(dir,"server-").toString());
            server.setPort(0);server.getConnector().setProperty("address","127.0.0.1");
            var c=server.addContext("",dir.toString());
            Tomcat.addServlet(c,"mvc",new DispatcherServlet(spring)).setLoadOnStartup(1);
            c.addServletMappingDecoded("/","mvc");
            server.start();
            uri=URI.create("http://127.0.0.1:"+server.getConnector().getLocalPort()+"/business-settings/startup-samples");
        }
        HttpResponse<String> hit(String token,String method) throws Exception {
            var q=HttpRequest.newBuilder(uri).method(method,HttpRequest.BodyPublishers.noBody());
            if(token!=null)q.header("Authorization","Bearer "+token);
            return HttpClient.newHttpClient().send(q.build(),HttpResponse.BodyHandlers.ofString());
        }
        public void close() throws Exception {try{server.stop();}finally{server.destroy();spring.close();}}
    }
}
