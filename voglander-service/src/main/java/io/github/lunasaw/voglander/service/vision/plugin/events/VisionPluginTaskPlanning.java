package io.github.lunasaw.voglander.service.vision.plugin.events;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;

import javax.sql.DataSource;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;

import static io.github.lunasaw.voglander.service.vision.plugin.events.VisionPluginEventCore.query;
import static io.github.lunasaw.voglander.service.vision.plugin.events.VisionPluginEventCore.write;
import static io.github.lunasaw.voglander.service.vision.plugin.events.VisionPluginEventReader.validId;

/** Deliberately only stores an owner-private held plan and immutable approval digests; never creates a native task or execution. */
public final class VisionPluginTaskPlanning {
    private static final Pattern PLUGIN=Pattern.compile("[a-z][a-z0-9-]*(?:\\.[a-z][a-z0-9-]*)+");
    private static final Pattern DETECTOR=Pattern.compile("fixture\\.[a-z][a-z0-9-]*(?:\\.[a-z][a-z0-9-]*)*");
    private static final Pattern PROFILE=Pattern.compile("[a-z0-9][a-z0-9.-]{0,47}");
    private static final Pattern VERSION=Pattern.compile("(?:0|[1-9][0-9]{0,7})(?:\\.(?:0|[1-9][0-9]{0,7})){2}");
    private static final Pattern REGION=Pattern.compile("[0-9]{6}");
    private static final Pattern ID=Pattern.compile("[a-zA-Z0-9_.-]{1,96}");
    private static final Pattern SHA=Pattern.compile("[a-f0-9]{64}");
    private static final int MAX_OWNER_PLANS=200;
    private static final ObjectMapper JSON=new ObjectMapper();
    private static final Comparator<Choice> ORDER=Comparator.comparing(Choice::pluginId).thenComparing(Choice::version)
        .thenComparing(Choice::detectorId).thenComparing(Choice::profileId);

    private final DataSource source;
    private final Clock clock;
    private final String site;
    private final TrustedProjection projection;
    private final RegionResolver regions;
    private final VisionPluginEventCore coordination;

    /**
     * Internal verified-cache adapter only. The operator must pre-load trusted signed projection facts for these exact
     * immutable digests. Must be non-blocking, local, no re-reading upload bodies or user-supplied paths, and no networking.
     * No implementation is installed by default; an upload acceptance receipt is not a detector/CPU safety claim.
     */
    @FunctionalInterface public interface TrustedProjection {
        List<VerifiedCandidate> load(String site, String zipSha, String manifestSha, String workerReportSha);
    }
    @FunctionalInterface public interface RegionResolver {
        Optional<String> label(String code,String catalogVersion);
    }
    public record VerifiedCandidate(String pluginId,String version,String detectorId,String profileId,String imageSha,
                                    String accelerator,String purpose) {}
    public record Capability(boolean createAvailable,boolean runtimeAvailable,boolean regionSubscriptionAvailable,String reason) {}
    public record Choice(String pluginId,String version,String detectorId,String profileId) {}
    public record Request(String title,String pluginId,String version,String detectorId,String profileId,
                          String regionCode,String regionVersion) {}
    public record Item(String id,String title,String pluginId,String version,String detectorId,String profileId,
                       String regionCode,String regionVersion,String regionLabel,String state,String deviceEvaluation) {}
    public record Outcome(Item item,boolean created) {}
    private record Snapshot(String regionCode,String regionVersion,String regionLabel) {}
    private record Registry(String plugin,String version,String zip,String manifest,String report,String profiles,String images) {}
    private record Stored(Item item,String digest) {}

    public static final class Refused extends RuntimeException {
        private final int status;
        private Refused(int status,String reason) {super(reason);this.status=status;}
        public int status(){return status;}
    }

    public VisionPluginTaskPlanning(DataSource source,Clock clock,String site,TrustedProjection projection,RegionResolver regions) {
        this.source=Objects.requireNonNull(source);
        this.clock=Objects.requireNonNull(clock);
        if (!match(ID,site,96)) throw new IllegalArgumentException("Invalid configured vision site");
        this.site=site;
        this.projection=projection;
        this.regions=Objects.requireNonNull(regions);
        this.coordination=new VisionPluginEventCore(source,clock);
    }

    public Capability capabilities() throws SQLException {
        boolean ready = projection != null && !catalog().isEmpty();
        return new Capability(ready,false,false,ready?"HELD_PLANS_ONLY":"TRUSTED_CPU_CATALOG_UNAVAILABLE");
    }

    public List<Choice> catalog() throws SQLException {
        if (projection == null) return List.of();
        try(var c=source.getConnection();var p=query(c,"""
            SELECT plugin_id,plugin_version,zip_sha256,manifest_sha256,evidence_sha256,runtime_profiles,image_set
            FROM tb_vision_plugin_version WHERE site_key=? AND lifecycle_state='PUBLISHED'
            ORDER BY plugin_id,plugin_version LIMIT 50
            """,site)){
            p.setQueryTimeout(4);
            try(var r=p.executeQuery()){
                var out=new ArrayList<Choice>();
                while(r.next()){
                    var row=registry(r);
                    for(var candidate:verified(row)) out.add(new Choice(candidate.pluginId,candidate.version,candidate.detectorId,candidate.profileId));
                }
                return out.stream().distinct().sorted(ORDER).limit(100).toList();
            }
        }
    }

    public Outcome create(long owner,String idempotencyKey,Request in) throws SQLException {
        var req=validate(owner,idempotencyKey,in);
        String key=sha(site+"\n"+idempotencyKey);
        String requestSha=sha(encode(req));
        return coordination.transaction(c->{
            var existing=existing(c,owner,key);
            if(existing!=null){
                if(!requestSha.equals(existing.digest)) throw refused(409,"TASK_REQUEST_CONFLICT");
                return new Outcome(existing.item,false);
            }
            try(var q=query(c,"SELECT COUNT(*) FROM tb_vision_plugin_task_plan WHERE site_key=? AND owner_id=?",site,owner);
                var rows=q.executeQuery()){
                if(rows.next() && rows.getLong(1)>=MAX_OWNER_PLANS) throw refused(409,"PRIVATE_PLAN_CAPACITY_REACHED");
            }
            if(projection==null) throw refused(503,"TRUSTED_CPU_CATALOG_UNAVAILABLE");
            var registry=published(c,req.pluginId,req.version);
            if(registry==null) throw refused(409,"PUBLISHED_CPU_SELECTION_UNAVAILABLE");
            var candidate=verified(registry).stream().filter(v->v.detectorId.equals(req.detectorId) && v.profileId.equals(req.profileId))
                .findFirst().orElseThrow(()->refused(409,"PUBLISHED_CPU_SELECTION_UNAVAILABLE"));
            String label=null;
            if(req.regionCode!=null) label=regions.label(req.regionCode,req.regionVersion)
                .orElseThrow(()->refused(409,"REGION_CATALOG_MISMATCH"));
            var snapshot=new Snapshot(req.regionCode,req.regionVersion,label);
            var id="vplan_"+UUID.randomUUID().toString().replace("-","");
            write(c,"""
                INSERT INTO tb_vision_plugin_task_plan
                (site_key,owner_id,plan_id,request_key_sha256,request_sha256,title,plugin_id,plugin_version,
                 zip_sha256,manifest_sha256,worker_report_sha256,image_sha256,profile_id,detector,
                 region_code,region_version,region_label,created_at_ms)
                VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
                """,site,owner,id,key,requestSha,req.title,req.pluginId,req.version,registry.zip,registry.manifest,registry.report,
                    candidate.imageSha,req.profileId,req.detectorId,req.regionCode,req.regionVersion,label,clock.millis());
            return new Outcome(item(id,req.title,req.pluginId,req.version,req.detectorId,req.profileId,snapshot),true);
        });
    }

    public List<Item> list(long owner,int limit) throws SQLException {
        if(owner<1||limit<1||limit>100) throw refused(400,"INVALID_TASK_WINDOW");
        try(var c=source.getConnection();var p=query(c,SELECT+" ORDER BY created_at_ms DESC,plan_id DESC LIMIT ?",site,owner,limit);var r=p.executeQuery()){
            var result=new ArrayList<Item>();
            while(r.next()) result.add(stored(r).item);
            return List.copyOf(result);
        }
    }

    public Optional<Item> detail(long owner,String task) throws SQLException {
        if(owner<1||!validId(task)||task.length()>64) return Optional.empty();
        try(var c=source.getConnection();var p=query(c,SELECT+" AND plan_id=?",site,owner,task);var r=p.executeQuery()){
            return r.next()?Optional.of(stored(r).item):Optional.empty();
        }
    }

    private Stored existing(Connection c,long owner,String hashedKey) throws SQLException {
        try(var p=query(c,SELECT+" AND request_key_sha256=?",site,owner,hashedKey);var r=p.executeQuery()){
            return r.next()?stored(r):null;
        }
    }

    private static final String SELECT="""
        SELECT plan_id,title,plugin_id,plugin_version,detector,profile_id,region_code,region_version,region_label,request_sha256
        FROM tb_vision_plugin_task_plan WHERE site_key=? AND owner_id=?
        """;

    private static Stored stored(ResultSet r) throws SQLException {
        var snapshot=new Snapshot(r.getString(7),r.getString(8),r.getString(9));
        return new Stored(item(r.getString(1),r.getString(2),r.getString(3),r.getString(4),r.getString(5),
            r.getString(6),snapshot),r.getString(10));
    }

    private static Item item(String id,String title,String plugin,String version,String detector,String profile,Snapshot snapshot){
        var state=snapshot.regionCode==null?"WAITING_FOR_RUNTIME":"WAITING_FOR_DEVICES";
        return new Item(id,title,plugin,version,detector,profile,snapshot.regionCode,snapshot.regionVersion,snapshot.regionLabel,state,"NOT_STARTED");
    }

    private Registry published(Connection c,String id,String version) throws SQLException {
        String lock=switch(c.getMetaData().getDatabaseProductName()){
            case "SQLite" -> ""; // Sequence write already holds SQLite's global writer lock.
            case "MySQL","MariaDB","PostgreSQL" -> " FOR UPDATE";
            default -> throw new SQLException("Unsupported vision task database");
        };
        try(var p=query(c,"""
            SELECT plugin_id,plugin_version,zip_sha256,manifest_sha256,evidence_sha256,runtime_profiles,image_set
            FROM tb_vision_plugin_version WHERE site_key=? AND plugin_id=? AND plugin_version=? AND lifecycle_state='PUBLISHED'
            """+lock,site,id,version);var r=p.executeQuery()){
            return r.next()?registry(r):null;
        }
    }

    private static Registry registry(ResultSet r)throws SQLException{
        return new Registry(r.getString(1),r.getString(2),r.getString(3),r.getString(4),r.getString(5),r.getString(6),r.getString(7));
    }

    private List<VerifiedCandidate> verified(Registry row){
        if(!match(SHA,row.zip,64)||!match(SHA,row.manifest,64)||!match(SHA,row.report,64)||row.profiles==null||row.images==null)
            return List.of();
        var profiles=List.of(row.profiles.split(",",-1));
        var images=List.of(row.images.split(",",-1));
        var supplied=projection.load(site,row.zip,row.manifest,row.report);
        if(supplied==null||supplied.size()>64)return List.of();
        return supplied.stream().filter(Objects::nonNull)
            .filter(v->row.plugin.equals(v.pluginId)&&row.version.equals(v.version)&&"CPU".equals(v.accelerator)
                &&"SYNTHETIC_NON_IDENTITY".equals(v.purpose)&&match(DETECTOR,v.detectorId,100)&&match(PROFILE,v.profileId,48)
                &&match(SHA,v.imageSha,64)&&profiles.contains(v.profileId)&&images.contains(v.profileId+"="+v.imageSha))
            .toList();
    }

    private static Request validate(long owner,String key,Request req){
        if(owner<1||!match(ID,key,96)||req==null||req.title==null||req.title.isBlank()||req.title.strip().length()>80
            ||req.title.codePoints().anyMatch(cp->Character.isISOControl(cp)||Character.getType(cp)==Character.FORMAT)
            ||!match(PLUGIN,req.pluginId,96)||!match(VERSION,req.version,32)||!match(DETECTOR,req.detectorId,100)
            ||!match(PROFILE,req.profileId,48)||((req.regionCode==null)!=(req.regionVersion==null))
            ||(req.regionCode!=null&&(!match(REGION,req.regionCode,6)||!match(ID,req.regionVersion,96))))
            throw refused(400,"INVALID_VISION_TASK_PLAN");
        return new Request(req.title.strip(),req.pluginId,req.version,req.detectorId,req.profileId,req.regionCode,req.regionVersion);
    }

    private static String encode(Object value){
        try{return JSON.writeValueAsString(value);}catch(JsonProcessingException e){throw new IllegalStateException("Invalid internal JSON");}
    }
    private static String sha(String value){
        try{return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));}
        catch(NoSuchAlgorithmException impossible){throw new IllegalStateException(impossible);}
    }
    private static boolean match(Pattern pattern,String value,int max){
        return value!=null&&value.length()<=max&&pattern.matcher(value).matches();
    }
    private static Refused refused(int status,String hint){return new Refused(status,hint);}
}
