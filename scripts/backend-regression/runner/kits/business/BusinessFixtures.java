package io.github.lunasaw.voglander.web.api.vision.plugin;

import java.io.*;
import java.nio.file.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;
import org.springframework.boot.ApplicationRunner;
import org.springframework.context.annotation.*;
import org.springframework.context.event.EventListener;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.context.support.ServletRequestHandledEvent;

import io.github.lunasaw.voglander.web.api.vision.plugin.VisionPluginRegistry.*;
import io.github.lunasaw.voglander.manager.manager.ImageAssetManager;
import io.github.lunasaw.voglander.service.image.ImageIngestCommand;
import io.github.lunasaw.voglander.service.image.ImageIngestService;
import io.github.lunasaw.voglander.intergration.wrapper.image.storage.LocalImageStorageService;
import io.github.lunasaw.voglander.client.service.image.ImageStorageService;

/**
 * Candidate test-only input, loaded in a disposable offline namespace.
 * No handler, HTTP filter, authorisation rule or application response is replaced.
 */
@Configuration(proxyBeanMethods=false)
public class BusinessFixtures {
    static final String CAMERA = "34020000001320000071";
    static final String CHANNEL = "34020000001320000072";
    static final String SITE = "vgl-qa";
    static final String PLUGIN = "vgl.synthetic";
    static final List<String> STAGES = List.of("VERIFIED", "BUILT", "SELF_TESTED");
    static final List<String> VERSIONS = List.of("1.2.3","1.2.4");
    static String zip(String version) {return (version.equals("1.2.3")?"a":"b").repeat(64);}
    static String manifest(String version) {return (version.equals("1.2.3")?"c":"d").repeat(64);}

    @Bean
    TrustedIntake inputReceipt() {
        return (site, upload) -> {
            if (!SITE.equals(site)) return null;
            for (String v : VERSIONS) {
                if (upload.equals("upload-" + v.replace('.', '-'))) {
                    return new ImportReceipt(site,PLUGIN,v,zip(v),manifest(v),List.of("cpu"));
                }
            }
            return null;
        };
    }

    @Bean
    TrustedWorkerEvidence workerProof() {
        return (site, report) -> {
            if (!SITE.equals(site)) return null;
            for (String v : VERSIONS) {
                for (int i=0; i<STAGES.size(); i++) {
                    if (report.equals(reportRef(v, i))) {
                        return new WorkerReceipt(site,PLUGIN,v,zip(v),manifest(v),STAGES.get(i),
                            Integer.toString(i+1).repeat(64), i==0?Map.of():Map.of("cpu","e".repeat(64)));
                    }
                }
            }
            return null;
        };
    }
    private static String reportRef(String version, int stage) {
        return "report-"+version.replace('.','-')+"-"+stage;
    }

    @Bean
    public SyntheticWorker syntheticWorker(VisionPluginRegistry registry) {
        return new SyntheticWorker(registry);
    }

    /** Emulate the absent external worker only. The real registry verifies each receipt and updates its store. */
    public static class SyntheticWorker {
        private final VisionPluginRegistry registry;
        public SyntheticWorker(VisionPluginRegistry registry){this.registry=registry;}
        @EventListener
        public synchronized void afterRegistration(ServletRequestHandledEvent request) {
            if (!"POST".equals(request.getMethod()) || !request.getRequestUrl().endsWith("/vision/plugin-versions")
                || request.getStatusCode()!=200) return;
            for (var it:registry.list()) {
                if (!PLUGIN.equals(it.pluginId()) || !VERSIONS.contains(it.version()) || !"UPLOADED".equals(it.state())) continue;
                for (int i=0;i<STAGES.size();i++) {
                    Item result=registry.advanceTrusted(PLUGIN,it.version(),reportRef(it.version(),i),i);
                    if (!STAGES.get(i).equals(result.state()) || result.revision()!=i+1) {
                        throw new IllegalStateException("unexpected trusted stage");
                    }
                    System.out.println("V4_RECEIPT "+result.version()+" "+result.state()+" "+result.revision());
                }
            }
        }
    }

    /** Same local storage implementation, one optional test fault on the delete port only. */
    @Bean @Primary
    ImageStorageService isolatedStorage() {
        return new LocalImageStorageService(Path.of("/runtime/objects"),"business-test") {
            final AtomicBoolean fault = new AtomicBoolean("1".equals(System.getenv("FAULT_DELETE")));
            @Override public boolean delete(String key) throws IOException {
                if (fault.compareAndSet(true,false)) {
                    System.out.println("V4_STORAGE_FAULT delete");
                    throw new IOException("simulated storage outage");
                }
                return super.delete(key);
            }
        };
    }
    @Bean
    ApplicationRunner syntheticFacts(JdbcTemplate db, ImageAssetManager images, ImageIngestService ingest) {
        return args -> {
            if (!"1".equals(System.getenv("OFFLINE_SYNTHETIC_ONLY"))
                    || !Path.of("/runtime").equals(Path.of("").toAbsolutePath())) throw new IllegalStateException("isolated runtime required");
            String actor = db.queryForObject("SELECT CAST(id AS TEXT) FROM tb_user WHERE username='admin'", String.class);
            db.update("INSERT INTO tb_device(device_id,status,name,ip,port,server_ip) VALUES(?,1,'VGL Camera','127.0.0.1',26666,'127.0.0.1')", CAMERA);
            db.update("INSERT INTO tb_device_channel(device_id,channel_id,status,name,last_seen_time) VALUES(?,?,1,'VGL Channel',CURRENT_TIMESTAMP)", CAMERA,CHANNEL);
            String payload="{\"payloadVersion\":1,\"deviceId\":\""+CAMERA+"\",\"channelId\":\""+CHANNEL+"\",\"collectionMode\":\"ONCE\"}";
            db.update("""
                INSERT INTO tb_biz_task(task_id,task_type,task_name,task_mode,state,last_execution_id,completed_time,
                planned_count,failed_count,payload,payload_version,owner_type,owner_id,biz_key,subject_type,subject_id,last_failure_code)
                VALUES('vgl-failed-task','IMAGE_COLLECTION','VGL-Failed','ONCE','FAILED','vgl-failed-execution',
                CURRENT_TIMESTAMP,1,1,?,1,'USER',?,?,'CAMERA',?,'CAPTURE_FAILED')
                """,payload,actor,"IMAGE_COLLECTION:"+CAMERA+":"+CHANNEL,CAMERA);
            db.update("""
                INSERT INTO tb_biz_task_execution(execution_id,task_id,planned_at,state,attempt_count,max_attempts,started_at,finished_at,failure_code,retryable)
                VALUES('vgl-failed-execution','vgl-failed-task',CURRENT_TIMESTAMP,'FAILED',3,3,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP,'CAPTURE_FAILED',1)
                """);
            db.update("""
                INSERT INTO tb_image_collection_config(task_id,device_id,channel_id,device_name_snapshot,channel_name_snapshot,capture_options)
                VALUES('vgl-failed-task',?,?,'VGL Camera','VGL Channel',?)
                """,CAMERA,CHANNEL,payload);
            // Deterministically seed a *previous* provider failure independent from the live fault-injection test.
            try (var input=Files.newInputStream(Path.of("/fixtures/vgl-synthetic.jpg"))) {
                var uploaded=ingest.ingestUpload(new ImageIngestCommand("USER",actor,null,"vgl-prior-fault",
                    "vgl-prior.jpg","image/jpeg","VGL-Prior-Failure"),input);
                String id=uploaded.getAssetId();
                int version = uploaded.getVersion()==null?0:uploaded.getVersion();
                if (!images.markDeleting(id,version,LocalDateTime.now()) ||
                    !images.markDeleteFailed(id,version+1,"STORAGE_DELETE_FAILED","simulated prior outage",LocalDateTime.now()) ||
                    !"DELETE_FAILED".equals(images.getByAssetId(id).getStatus())) throw new IllegalStateException("seed failed");
            }
            Files.writeString(Path.of("/runtime/ready"), "ready");
        };
    }
}
