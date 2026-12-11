package io.github.lunasaw.voglander.service.vision.plugin.events;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.lunasaw.voglander.client.domain.image.ImageContent;
import io.github.lunasaw.voglander.client.domain.image.ImagePromoteCommand;
import io.github.lunasaw.voglander.client.domain.image.ImageStageCommand;
import io.github.lunasaw.voglander.client.service.image.ImageStorageService;
import io.github.lunasaw.voglander.intergration.wrapper.image.storage.LocalImageStorageService;

import javax.sql.DataSource;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.regex.Pattern;

import static io.github.lunasaw.voglander.service.vision.plugin.events.VisionPluginEventCore.query;
import static io.github.lunasaw.voglander.service.vision.plugin.events.VisionPluginEventCore.write;

/**
 * Opt-in trusted archive index. Instantiate with a dedicated, physically isolated object store
 * and only wire registration from a vetted runtime evidence importer. Never deserialize Receipt from user/plugin input.
 */
public final class PersistentVisionClipArchive implements VisionClipEvidence.ArchiveProvider {
    public static final String WORKER_NODE="vision-evidence";
    private static final Pattern ID=Pattern.compile("[A-Za-z0-9_-]{1,128}");
    private static final Pattern OBJECT=Pattern.compile("clip_[a-f0-9]{32}");
    private static final Pattern SHA=Pattern.compile("[a-f0-9]{64}");
    private static final ObjectMapper JSON=new ObjectMapper();
    private static final long GRANT_MS=60_000;
    private static final long RETENTION_LIMIT_MS=Duration.ofDays(30).toMillis();

    private final DataSource source;
    private final ImageStorageService storage;
    private final Clock clock;
    private final VisionPluginEventCore coordination;

    private PersistentVisionClipArchive(DataSource source, ImageStorageService physicallyIsolatedStorage, Clock clock) {
        this.source=Objects.requireNonNull(source);
        this.storage=Objects.requireNonNull(physicallyIsolatedStorage);
        this.clock=Objects.requireNonNull(clock);
        this.coordination=new VisionPluginEventCore(source, clock);
    }

    /**
     * For an explicitly provisioned local worker only. There is no automatic Spring bean, default path or fallback to
     * the ordinary image store. The operator must supply all real ordinary image roots for overlap checking.
     */
    public static PersistentVisionClipArchive openLocal(DataSource source,Path privateRoot,List<Path> ordinaryRoots,Clock clock)throws IOException{
        if(ordinaryRoots==null||ordinaryRoots.isEmpty())throw new IOException("Missing ordinary storage isolation roots");
        var safe=existingDirectory(privateRoot);
        try{
            if(Files.getPosixFilePermissions(safe,LinkOption.NOFOLLOW_LINKS).stream()
                .anyMatch(p->p.name().startsWith("GROUP_")||p.name().startsWith("OTHERS_")))
                throw new IOException("Evidence storage root must be private");
        }catch(UnsupportedOperationException unavailable){throw new IOException("Cannot attest local evidence root privacy",unavailable);}
        for(Path ordinary:ordinaryRoots){
            var other=existingDirectory(ordinary);
            if(safe.startsWith(other)||other.startsWith(safe))throw new IOException("Evidence storage overlaps ordinary image storage");
        }
        return new PersistentVisionClipArchive(source,new LocalImageStorageService(safe,WORKER_NODE,clock),clock);
    }

    private static Path existingDirectory(Path path)throws IOException{
        if(path==null||!path.isAbsolute()||!Files.isDirectory(path,LinkOption.NOFOLLOW_LINKS))
            throw new IOException("Local storage root must be an existing absolute directory");
        return path.toRealPath();
    }

    public record Receipt(String site,String task,String execution,String eventId,long cursor,
                          String sha256,String mediaType,int length,long recordingStartMs,long offsetMs,
                          long durationMs,long retainUntilMs) {}
    public record Registration(String objectId,long revision) {}

    public static final class Rejected extends RuntimeException {
        private Rejected(){super("Evidence enrollment unavailable, expired, or inconsistent");}
    }

    /**
     * Processes bytes from a trusted importer, not HTTP. The permanent object is never publicly addressable.
     * The SQL row becomes visible atomically after immutable object promotion and a repeated authoritative scope check.
     * A failed or uncertain commit may leave an inaccessible private orphan; no automatic deletion after promotion.
     */
    public Registration register(Receipt receipt,InputStream content)throws IOException,SQLException{
        try(var owned=Objects.requireNonNull(content)){
            validate(receipt,clock.millis());
            try(var c=source.getConnection()){
                if(!eventMatches(c,receipt,""))throw new Rejected();
                var existing=row(c,receipt.cursor);
                if(existing!=null)return replay(existing,receipt);
            }
            String object="clip_"+UUID.randomUUID().toString().replace("-","");
            String key=storageKey(object,receipt.mediaType);
            var stage=storage.stage(new ImageStageCommand(object,WORKER_NODE,receipt.length),owned);
            try{
                if(stage.fileSize()!=receipt.length||!receipt.sha256.equals(stage.checksum()))
                    throw new IOException("Evidence object failed verification");
                try(var staged=storage.openStaged(stage.stagingKey())){
                    byte[] prefix=staged.readNBytes(12);
                    if(prefix.length!=12||!containerPrefix(receipt.mediaType,prefix,receipt.length))
                        throw new IOException("Evidence object failed verification");
                }
                var stored=storage.promote(new ImagePromoteCommand(stage.stagingKey(),key));
                if(stored.fileSize()!=receipt.length||!key.equals(stored.storageKey()))
                    throw new IOException("Evidence object was not promoted as expected");
            }finally{
                // This is the provider-returned private temporary key for this particular stage only.
                // Never delete a promoted object based solely on a failed SQL outcome or a re-used receipt.
                storage.discardStaged(stage.stagingKey());
            }
            return coordination.transaction(c->{
                validate(receipt,clock.millis());
                if(!eventMatches(c,receipt,lock(c)))throw new Rejected();
                var existing=row(c,receipt.cursor);
                if(existing!=null)return replay(existing,receipt);
                write(c,"""
                    INSERT INTO tb_vision_clip_archive
                      (event_cursor,site_key,task_id,execution_id,event_id,object_id,storage_key,object_sha256,media_type,
                       byte_length,recording_start_ms,offset_ms,duration_ms,retain_until_ms)
                    VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?)
                    """,receipt.cursor,receipt.site,receipt.task,receipt.execution,receipt.eventId,object,key,receipt.sha256,
                    receipt.mediaType,receipt.length,receipt.recordingStartMs,receipt.offsetMs,receipt.durationMs,receipt.retainUntilMs);
                return new Registration(object,1);
            });
        }
    }

    /** Internal terminal tombstone. The immutable bytes remain private; lifecycle cleanup is a separate operation. */
    public boolean revoke(String authorizedSite,String authorizedTask,long cursor)throws SQLException{
        return coordination.transaction(c->{
            var found=row(c,cursor);
            if(found==null||found.revoked||!found.receipt.site.equals(authorizedSite)||!found.receipt.task.equals(authorizedTask))
                return false;
            write(c,"UPDATE tb_vision_clip_archive SET revoked_at_ms=?,revision=revision+1,grant_until_ms=0 "
                +"WHERE event_cursor=? AND revision=? AND revoked_at_ms IS NULL",clock.millis(),cursor,found.revision);
            return true;
        });
    }

    @Override public Optional<VisionClipEvidence.Binding> resolve(VisionClipEvidence.Event event)throws IOException{
        if(event==null)return Optional.empty();
        try{
            long now=clock.millis();
            Row selected;
            try(var c=source.getConnection()){
                selected=row(c,event.cursor());
                if(!usable(selected,event,now)||!eventMatches(c,selected.receipt,""))return Optional.empty();
            }
            if(!storage.exists(selected.key))return Optional.empty();
            if(selected.grant<=now){
                selected=coordination.transaction(c->{
                    var current=row(c,event.cursor());
                    long issued=clock.millis();
                    if(!usable(current,event,issued)||!eventMatches(c,current.receipt,lock(c)))return null;
                    if(current.grant>issued)return current;
                    long expiry=Math.min(current.receipt.retainUntilMs,issued+GRANT_MS);
                    write(c,"UPDATE tb_vision_clip_archive SET grant_until_ms=? WHERE event_cursor=? AND revision=? "
                        +"AND revoked_at_ms IS NULL",expiry,event.cursor(),current.revision);
                    return current.withGrant(expiry);
                });
            }
            if(!usable(selected,event,clock.millis())||selected.grant<=clock.millis())return Optional.empty();
            return Optional.of(selected.binding());
        }catch(SQLException unavailable){throw new IOException("Evidence source unavailable",unavailable);}
    }

    @Override public InputStream open(VisionClipEvidence.Binding expected)throws IOException{
        if(expected==null)throw new IOException("Evidence source unavailable");
        Row found;
        try(var c=source.getConnection()){
            found=row(c,expected.cursor());
            long now=clock.millis();
            if(found==null||found.revoked||found.grant<=now||found.receipt.retainUntilMs<=now||!found.binding().equals(expected)
                ||!validKey(found)||!eventMatches(c,found.receipt,""))throw new IOException("Evidence source unavailable");
        }catch(SQLException unavailable){throw new IOException("Evidence source unavailable",unavailable);}
        ImageContent opened=storage.open(found.key);
        if(opened.contentLength()!=found.receipt.length){
            opened.close();
            throw new IOException("Evidence source unavailable");
        }
        return new FilterInputStream(opened.inputStream()){
            @Override public void close()throws IOException{opened.close();}
        };
    }

    private static boolean usable(Row row,VisionClipEvidence.Event event,long now){
        if(row==null||row.revoked||row.receipt.retainUntilMs<=now||!validKey(row))return false;
        var r=row.receipt;
        return r.site.equals(event.site())&&r.task.equals(event.task())&&r.execution.equals(event.execution())
            &&r.eventId.equals(event.eventId())&&r.cursor==event.cursor()&&r.recordingStartMs+r.offsetMs==event.observedAtMs();
    }

    private Registration replay(Row row,Receipt receipt){
        if(row.revoked||row.receipt.retainUntilMs<=clock.millis()||!row.receipt.equals(receipt)||!validKey(row))throw new Rejected();
        return new Registration(row.object,row.revision);
    }

    private static boolean eventMatches(Connection c,Receipt r,String lock)throws SQLException{
        // Require current real task-site ownership/pin, the originating execution, and the exact committed event.
        String check="""
            SELECT e.canonical_payload
            FROM tb_vision_plugin_event e JOIN tb_biz_task t ON t.task_id=e.task_id
            JOIN tb_biz_task_execution x ON x.execution_id=e.execution_id AND x.task_id=t.task_id
            JOIN tb_vision_plugin_task_binding p ON p.site_key=e.site_key AND p.task_id=t.task_id
            WHERE e.event_cursor=? AND e.site_key=? AND e.task_id=? AND e.execution_id=? AND e.event_id=?
              AND t.task_type='VISION_PLUGIN' AND t.owner_type='USER' AND t.organization_id=e.site_key
              AND p.owner_id>0 AND CAST(p.owner_id AS %s)=t.owner_id AND p.detector=e.detector
            """;
        // All supported databases accept CHAR as a CAST target except PostgreSQL's default CHAR(1).
        String type=c.getMetaData().getDatabaseProductName().equals("PostgreSQL")?"VARCHAR":"CHAR";
        try(var p=query(c,check.formatted(type)+lock,r.cursor,r.site,r.task,r.execution,r.eventId);var rows=p.executeQuery()){
            if(!rows.next())return false;
            String body=rows.getString(1);
            if(body==null||body.length()>65_536)return false;
            try{
                var at=JSON.readTree(body).path("time").textValue();
                return at!=null&&Instant.parse(at).toEpochMilli()==Math.addExact(r.recordingStartMs,r.offsetMs);
            }catch(IOException|RuntimeException invalid){return false;}
        }
    }

    private record Row(Receipt receipt,String object,String key,long grant,long revision,boolean revoked){
        Row withGrant(long g){return new Row(receipt,object,key,g,revision,revoked);}
        VisionClipEvidence.Binding binding(){
            return new VisionClipEvidence.Binding(receipt.site,receipt.task,receipt.execution,receipt.eventId,receipt.cursor,object,
                receipt.sha256,receipt.mediaType,receipt.length,receipt.recordingStartMs,receipt.offsetMs,receipt.durationMs,grant);
        }
    }
    private static Row row(Connection c,long cursor)throws SQLException{
        try(var p=query(c,"""
            SELECT site_key,task_id,execution_id,event_id,object_id,storage_key,object_sha256,media_type,byte_length,
                   recording_start_ms,offset_ms,duration_ms,retain_until_ms,grant_until_ms,revision,revoked_at_ms
            FROM tb_vision_clip_archive WHERE event_cursor=?
            """,cursor);var r=p.executeQuery()){
            return r.next()?row(r,cursor):null;
        }
    }

    private static Row row(ResultSet r,long cursor)throws SQLException{
        return new Row(new Receipt(r.getString(1),r.getString(2),r.getString(3),r.getString(4),cursor,r.getString(7),
            r.getString(8),r.getInt(9),r.getLong(10),r.getLong(11),r.getLong(12),r.getLong(13)),
            r.getString(5),r.getString(6),r.getLong(14),r.getLong(15),r.getObject(16)!=null);
    }

    private static String lock(Connection c)throws SQLException{
        return switch(c.getMetaData().getDatabaseProductName()){
            case "SQLite" -> "";
            case "PostgreSQL","MySQL","MariaDB" -> " FOR UPDATE";
            default -> throw new SQLException("Unsupported vision archive database");
        };
    }

    private static String storageKey(String object,String mime){
        return "images/vision-clip/"+object+("video/mp4".equals(mime)?".mp4":".webm");
    }

    private static boolean validKey(Row row){
        return row.object!=null&&OBJECT.matcher(row.object).matches()&&validMedia(row.receipt.mediaType)
            &&storageKey(row.object,row.receipt.mediaType).equals(row.key);
    }
    private static boolean containerPrefix(String mime,byte[] prefix,int bytes){
        if("video/webm".equals(mime))return VisionClipEvidence.magic(mime,prefix);
        long firstBox=Integer.toUnsignedLong(java.nio.ByteBuffer.wrap(prefix,0,4).getInt());
        return firstBox>=12&&firstBox<=bytes&&prefix[4]=='f'&&prefix[5]=='t'&&prefix[6]=='y'&&prefix[7]=='p';
    }
    private static boolean validMedia(String mime){return "video/mp4".equals(mime)||"video/webm".equals(mime);}
    private static boolean id(String value){return value!=null&&ID.matcher(value).matches();}

    private static void validate(Receipt r,long now){
        if(r==null||!id(r.site)||!id(r.task)||!id(r.execution)||!id(r.eventId)||r.cursor<1||r.sha256==null
            ||!SHA.matcher(r.sha256).matches()||!validMedia(r.mediaType)||r.length<12||r.length>VisionClipEvidence.MAX_CLIP_BYTES
            ||r.recordingStartMs<0||r.offsetMs<0||r.durationMs<=r.offsetMs||r.durationMs>120_000
            ||r.retainUntilMs<=now||r.retainUntilMs-now>RETENTION_LIMIT_MS)throw new Rejected();
    }
}
