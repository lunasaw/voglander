package io.github.lunasaw.voglander.service.vision.plugin.events;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;

import javax.sql.DataSource;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.SQLException;
import java.time.Clock;
import java.time.DateTimeException;
import java.time.Instant;
import java.util.HexFormat;
import java.util.Objects;
import java.util.Optional;
import java.util.regex.Pattern;

/** Server-only join of an authorized persisted event to a verified immutable evidence object. No source is installed by default. */
public final class VisionClipEvidence {
    public static final int MAX_CLIP_BYTES=32*1024*1024;
    private static final long MAX_DURATION_MS=120_000;
    private static final long MAX_GRANT_MS=120_000;
    private static final Pattern ID=Pattern.compile("[A-Za-z0-9_-]{1,128}");
    private static final Pattern SHA=Pattern.compile("[a-f0-9]{64}");
    private static final ObjectMapper JSON=new ObjectMapper();

    private final DataSource data;
    private final Clock clock;

    public VisionClipEvidence(DataSource data,Clock clock) {
        this.data=Objects.requireNonNull(data);
        this.clock=Objects.requireNonNull(clock);
    }

    /** Implement with a local platform-owned index and immutable recording storage. No redirects or plugin-provided paths.
     * Resolve must only read metadata; open may read bounded bytes for the exact selected immutable object.
     * The provider must attest the codec, presentation duration and frame mapping before exposing a clip.
     */
    public interface ArchiveProvider {
        Optional<Binding> resolve(Event authorizedEvent) throws IOException;
        InputStream open(Binding verifiedBinding) throws IOException;
    }

    public record Event(String site,String task,String execution,String eventId,long cursor,long observedAtMs) {}
    public record Binding(String site,String task,String execution,String eventId,long cursor,String objectId,String sha256,
                          String mediaType,int length,long recordingStartMs,long offsetMs,long durationMs,long expiresAtMs) {}
    public record Selected(Binding binding,String version) {}

    public Optional<Selected> find(String trustedSite,String trustedTask,long cursor,ArchiveProvider provider)
        throws SQLException,IOException {
        if(provider==null||!isId(trustedSite)||!isId(trustedTask)||cursor<1)return Optional.empty();
        var event=event(trustedSite,trustedTask,cursor);
        if(event.isEmpty()) return Optional.empty();
        return provider.resolve(event.get()).filter(binding->valid(event.get(),binding)).map(b->new Selected(b,fingerprint(b)));
    }

    /** Reads only after site/task/event authorization, never using a caller-supplied path, device or archive reference. */
    public byte[] read(ArchiveProvider provider,Selected selected)throws IOException {
        var b=selected.binding;
        if(b.expiresAtMs<=clock.millis())throw new IOException("clip no longer available");
        try(var stream=provider.open(b)){
            if(stream==null)throw new IOException("clip no longer available");
            byte[] bytes=new byte[b.length];
            if(stream.readNBytes(bytes,0,b.length)!=b.length||stream.read()!=-1
                ||!magic(b.mediaType,bytes)
                ||!MessageDigest.isEqual(HexFormat.of().parseHex(b.sha256),hash(bytes)))throw new IOException("clip no longer available");
            return bytes;
        }
    }

    private Optional<Event> event(String site,String task,long cursor)throws SQLException {
        try(var c=data.getConnection(); var p=c.prepareStatement("""
            SELECT execution_id,event_id,canonical_payload FROM tb_vision_plugin_event
            WHERE site_key=? AND task_id=? AND event_cursor=?
            """)){
            p.setQueryTimeout(4);
            p.setString(1,site);p.setString(2,task);p.setLong(3,cursor);
            try(var r=p.executeQuery()){
                if(!r.next())return Optional.empty();
                var execution=r.getString(1);
                var id=r.getString(2);
                var saved=r.getString(3);
                if(!isId(execution)||!isId(id)||saved==null||saved.length()>65_536)return Optional.empty();
                try{
                    var time=JSON.readTree(saved).path("time").textValue();
                    return time==null?Optional.empty():Optional.of(new Event(site,task,execution,id,cursor,Instant.parse(time).toEpochMilli()));
                }catch(JsonProcessingException|DateTimeException|ArithmeticException malformed){return Optional.empty();}
            }
        }
    }

    private boolean valid(Event e,Binding b){
        long now=clock.millis();
        if(b==null||!e.site.equals(b.site)||!e.task.equals(b.task)||!e.execution.equals(b.execution)||!e.eventId.equals(b.eventId)
            ||e.cursor!=b.cursor||!isId(b.objectId)||b.sha256==null||!SHA.matcher(b.sha256).matches()
            ||!("video/mp4".equals(b.mediaType)||"video/webm".equals(b.mediaType))||b.length<12||b.length>MAX_CLIP_BYTES
            ||b.durationMs<=0||b.durationMs>MAX_DURATION_MS||b.offsetMs<0||b.offsetMs>=b.durationMs
            ||b.recordingStartMs<0||b.expiresAtMs<=now||b.expiresAtMs-now>MAX_GRANT_MS)return false;
        try{return Math.addExact(b.recordingStartMs,b.offsetMs)==e.observedAtMs;}
        catch(ArithmeticException overflow){return false;}
    }

    private static boolean magic(String type,byte[] bytes){
        if("video/webm".equals(type)){
            return bytes[0]==0x1a&&bytes[1]==0x45&&bytes[2]==(byte)0xdf&&bytes[3]==(byte)0xa3;
        }
        long firstBox=Integer.toUnsignedLong(ByteBuffer.wrap(bytes,0,4).getInt());
        return firstBox>=12&&firstBox<=bytes.length&&bytes[4]=='f'&&bytes[5]=='t'&&bytes[6]=='y'&&bytes[7]=='p';
    }

    private static String fingerprint(Binding b){
        // A version selector for this immutable grant, never a credential; it changes on renewal or replacement.
        var text=String.join("\n",b.site,b.task,b.execution,b.eventId,Long.toString(b.cursor),b.objectId,b.sha256,b.mediaType,
            Integer.toString(b.length),Long.toString(b.recordingStartMs),Long.toString(b.offsetMs),Long.toString(b.durationMs),
            Long.toString(b.expiresAtMs));
        return HexFormat.of().formatHex(hash(text.getBytes(StandardCharsets.UTF_8)));
    }
    private static byte[] hash(byte[] bytes){
        try{return MessageDigest.getInstance("SHA-256").digest(bytes);}
        catch(NoSuchAlgorithmException impossible){throw new IllegalStateException(impossible);}
    }
    private static boolean isId(String value){return value!=null&&ID.matcher(value).matches();}
}
