package io.github.lunasaw.voglander.web.api.vision.plugin.events;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.lunasaw.voglander.intergration.wrapper.image.storage.LocalImageStorageService;
import io.github.lunasaw.voglander.service.vision.plugin.events.PersistentVisionClipArchive;
import io.github.lunasaw.voglander.service.vision.plugin.events.VisionPluginRuntimeTask;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.sqlite.SQLiteConfig;
import org.sqlite.SQLiteDataSource;
import org.springframework.core.io.FileSystemResource;
import org.springframework.jdbc.datasource.init.ScriptUtils;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import static org.junit.jupiter.api.Assertions.*;

final class PersistentVisionClipArchiveTest {
    @TempDir Path dir;
    private static final ObjectMapper JSON=new ObjectMapper();
    private static final String SITE="site-a",TASK="task-a",EXEC="execution-a",WORKER="vision-evidence";
    private static final long START=Instant.parse("2026-12-08T05:00:00Z").toEpochMilli();

    @Test void actualObjectAndMappingSurviveRestartInScopeAndNeverExposeMissingOrDeleted()throws Exception{
        var ds=newDataSource();
        migrate(ds);
        long cursor=saveHit(ds,"evidence-hit");
        byte[] bytes=bytes();
        var root=privateRoot("private-archive");
        var storage=new LocalImageStorageService(root,WORKER);
        var ordinary=Files.createDirectory(dir.resolve("normal-images"));
        assertThrows(IOException.class,()->PersistentVisionClipArchive.openLocal(ds,root,List.of(root),Clock.systemUTC()));
        assertThrows(IOException.class,()->PersistentVisionClipArchive.openLocal(ds,root,List.of(dir),Clock.systemUTC()));
        var archive=PersistentVisionClipArchive.openLocal(ds,root,List.of(ordinary),Clock.systemUTC());
        var retained=System.currentTimeMillis()+3_600_000;
        var receipt=receipt("evidence-hit",cursor,bytes,retained);
        var waiting=new CountDownLatch(1);
        var pool=Executors.newFixedThreadPool(2);
        try{
            var one=pool.submit(()->{waiting.await();return archive.register(receipt,new ByteArrayInputStream(bytes));});
            var two=pool.submit(()->{waiting.await();return archive.register(receipt,new ByteArrayInputStream(bytes));});
            waiting.countDown();
            assertEquals(one.get(15,TimeUnit.SECONDS),two.get(15,TimeUnit.SECONDS));
        }finally{pool.shutdownNow();}
        assertEquals(1,rows(ds));
        String oldPath;
        try(var web=new VisionClipEvidenceHttpTest.Server(dir,ds,archive,true)){
            var grant=web.get(path(cursor),"owner",null);
            assertEquals(200,grant.statusCode());
            assertEquals(2300,JSON.readTree(grant.body()).path("offsetMs").asInt());
            oldPath=JSON.readTree(grant.body()).path("mediaPath").asText();
            assertFalse(oldPath.contains(root.toString()));
            assertEquals(403,web.get(oldPath,"peer",null).statusCode());
            assertEquals(403,web.get(oldPath.replace("/task-a/","/task-b/"),"owner",null).statusCode());
        }
        var restarted=PersistentVisionClipArchive.openLocal(ds,root,List.of(ordinary),Clock.systemUTC());
        try(var web=new VisionClipEvidenceHttpTest.Server(dir,ds,restarted,true)){
            assertArrayEquals(bytes,web.get(oldPath,"owner",null).body());
            assertTrue(restarted.revoke(SITE,TASK,cursor));
            assertFalse(restarted.revoke(SITE,TASK,cursor));
            assertEquals(404,web.get(oldPath,"owner",null).statusCode());
            assertThrows(PersistentVisionClipArchive.Rejected.class,()->restarted.register(receipt,new ByteArrayInputStream(bytes)));
        }
        long missing=saveHit(ds,"physically-missing");
        var stored=restarted.register(receipt("physically-missing",missing,bytes,retained),new ByteArrayInputStream(bytes));
        try(var c=ds.getConnection();var st=c.createStatement();var r=st.executeQuery(
            "SELECT storage_key FROM tb_vision_clip_archive WHERE event_cursor="+missing)){
            assertTrue(r.next());assertTrue(storage.delete(r.getString(1)));
        }
        try(var web=new VisionClipEvidenceHttpTest.Server(dir,ds,restarted,true)){
            assertEquals(404,web.get(path(missing),"owner",null).statusCode());
        }
        long expiring=saveHit(ds,"expiring");
        restarted.register(receipt("expiring",expiring,bytes,retained),new ByteArrayInputStream(bytes));
        try(var c=ds.getConnection();var st=c.createStatement()){
            st.execute("UPDATE tb_vision_clip_archive SET retain_until_ms=1 WHERE event_cursor="+expiring);
        }
        try(var web=new VisionClipEvidenceHttpTest.Server(dir,ds,restarted,true)){
            assertEquals(404,web.get(path(expiring),"owner",null).statusCode());
        }
        assertFalse(stored.objectId().isBlank());
    }

    @Test void failedWriteAndWrongClaimsCannotCreateReadableRows()throws Exception {
        var ds=newDataSource();
        migrate(ds);
        var root=privateRoot("isolated-archive");
        var storage=new LocalImageStorageService(root,WORKER);
        var ordinary=Files.createDirectory(dir.resolve("normal-images"));
        assertThrows(IOException.class,()->PersistentVisionClipArchive.openLocal(ds,root,List.of(root),Clock.systemUTC()));
        assertThrows(IOException.class,()->PersistentVisionClipArchive.openLocal(ds,root,List.of(dir),Clock.systemUTC()));
        var archive=PersistentVisionClipArchive.openLocal(ds,root,List.of(ordinary),Clock.systemUTC());
        var bytes=bytes(); var retain=System.currentTimeMillis()+3_600_000;
        var cursor=saveHit(ds,"failed");
        var valid=receipt("failed",cursor,bytes,retain);
        assertThrows(IOException.class,()->archive.register(valid,new InputStream(){
            @Override public int read()throws IOException{throw new IOException("synthetic write interruption");}
        }));
        assertEquals(0,rows(ds));
        assertEquals(0,storage.listFinalKeys().size());
        assertThrows(PersistentVisionClipArchive.Rejected.class,()->archive.register(receipt("mismatch",cursor,bytes,retain),
            new ByteArrayInputStream(bytes)));
        byte[] altered=bytes.clone();altered[altered.length-1]^=42;
        assertThrows(IOException.class,()->archive.register(valid,new ByteArrayInputStream(altered)));
        assertEquals(0,rows(ds));
        assertEquals(0,storage.listFinalKeys().size());
        try(var c=ds.getConnection();var st=c.createStatement()){
            st.execute("""
                CREATE TRIGGER induced_registration_failure BEFORE INSERT ON tb_vision_clip_archive
                BEGIN SELECT raise(ABORT,'synthetic failure'); END
                """);
        }
        assertThrows(java.sql.SQLException.class,()->archive.register(valid,new ByteArrayInputStream(bytes)));
        try(var web=new VisionClipEvidenceHttpTest.Server(dir,ds,archive,true)){
            assertEquals(404,web.get(path(cursor),"owner",null).statusCode());
        }
        assertEquals(0,rows(ds));
        assertEquals(1,storage.listFinalKeys().size()); // Only a private, unreachable orphan remains; no automatic deletion.
    }

    private Path privateRoot(String name)throws IOException{
        return Files.createDirectory(dir.resolve(name),PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
    }

    private SQLiteDataSource newDataSource(){
        var config=new SQLiteConfig();config.setBusyTimeout(10_000);config.enforceForeignKeys(true);
        var ds=new SQLiteDataSource(config);ds.setUrl("jdbc:sqlite:"+dir.resolve("evidence.db"));return ds;
    }
    private static void migrate(SQLiteDataSource ds)throws Exception{
        try(var c=ds.getConnection()){
            for(String name:List.of("voglander-sqlite.sql","migration/sqlite/1.0.27-vision-plugin-events.sql","migration/sqlite/1.0.31-vision-plugin-native-task.sql",
                "migration/sqlite/1.0.34-vision-clip-archive.sql","migration/sqlite/1.0.34-vision-clip-archive.sql")){
                ScriptUtils.executeSqlScript(c,new FileSystemResource(Path.of("../sql",name)));
            }
        }
    }
    private static long saveHit(SQLiteDataSource ds,String event)throws Exception{
        try(var c=ds.getConnection();var st=c.createStatement()){
            st.execute("INSERT OR IGNORE INTO tb_biz_task(task_id,task_type,task_name,task_mode,state,payload,payload_version,owner_type,owner_id,organization_id)"
                +" VALUES ('task-a','VISION_PLUGIN','test','ONCE','RUNNING','{}',1,'USER','7','site-a')");
            try(var p=c.prepareStatement("""
                INSERT OR IGNORE INTO tb_biz_task_execution(execution_id,task_id,planned_at,state,attempt_count,max_attempts,claim_token,lease_until)
                VALUES ('execution-a','task-a',?,'RUNNING',1,2,'test-archive-claim-token',?)
                """)){
                p.setObject(1,LocalDateTime.now());p.setObject(2,LocalDateTime.now().plusMinutes(2));p.executeUpdate();
            }
        }
        var runtime=new VisionPluginRuntimeTask(ds,Clock.systemDefaultZone(),SITE,(site,id,v,p,d)->
            Optional.of(new VisionPluginRuntimeTask.PublishedProfile(id,v,"a".repeat(64),p,d,"CPU")));
        runtime.bind(7,TASK,"safe.fixture","1.0.0","cpu","fixture.shape");
        String json="""
          {"specversion":"1.0","id":"%s","type":"voglander.vision.detected.v1","source":"urn:voglander:execution:execution-a",
           "time":"2026-12-08T05:00:02.300Z","data":{"detectionType":"fixture.shape","confidence":1}}
          """.formatted(event);
        return runtime.append(new VisionPluginRuntimeTask.Claim(TASK,EXEC,1,"test-archive-claim-token"),
            json.getBytes(StandardCharsets.UTF_8)).cursor();
    }
    private static int rows(SQLiteDataSource ds)throws Exception{
        try(var c=ds.getConnection();var st=c.createStatement();var r=st.executeQuery("SELECT COUNT(*) FROM tb_vision_clip_archive")){
            return r.next()?r.getInt(1):0;
        }
    }
    private static byte[] bytes()throws IOException{
        var file=System.getenv("VOG_SYNTHETIC_MEDIA_MP4");
        return file==null?HexFormat.of().parseHex("000000146674797069736f6d0000000069736f6d"):Files.readAllBytes(Path.of(file));
    }
    private static PersistentVisionClipArchive.Receipt receipt(String event,long cursor,byte[] data,long retained)throws Exception{
        return new PersistentVisionClipArchive.Receipt(SITE,TASK,EXEC,event,cursor,
            HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data)),
            "video/mp4",data.length,START,2300,4400,retained);
    }
    private static String path(long cursor){return "/api/v1/vision/plugins/tasks/task-a/events/"+cursor+"/evidence";}
}
