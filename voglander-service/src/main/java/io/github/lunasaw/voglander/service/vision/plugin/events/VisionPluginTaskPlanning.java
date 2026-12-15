package io.github.lunasaw.voglander.service.vision.plugin.events;

import com.alibaba.fastjson2.JSONObject;
import com.alibaba.fastjson2.JSONWriter;
import io.github.lunasaw.voglander.manager.manager.vision.VisionPluginEventManager;
import io.github.lunasaw.voglander.manager.manager.vision.VisionPluginPlanManager;

import javax.sql.DataSource;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.SQLException;
import java.time.Clock;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.regex.Pattern;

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
    private static final Comparator<Choice> ORDER=Comparator.comparing(Choice::pluginId).thenComparing(Choice::version)
        .thenComparing(Choice::detectorId).thenComparing(Choice::profileId);

    private final Clock clock;
    private final String site;
    private final TrustedProjection projection;
    private final RegionResolver regions;
    private final VisionPluginPlanManager plans;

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

    public static final class Refused extends RuntimeException {
        private final int status;
        private Refused(int status,String reason) {super(reason);this.status=status;}
        public int status(){return status;}
    }

    public VisionPluginTaskPlanning(DataSource source,Clock clock,String site,TrustedProjection projection,RegionResolver regions) {
        this(clock, site, projection, regions, new VisionPluginEventManager(Objects.requireNonNull(source)));
    }

    public VisionPluginTaskPlanning(Clock clock, String site, TrustedProjection projection, RegionResolver regions,
                                    VisionPluginEventManager events) {
        this.plans = new VisionPluginPlanManager(Objects.requireNonNull(events));
        this.clock=Objects.requireNonNull(clock);
        if (!match(ID,site,96)) throw new IllegalArgumentException("Invalid configured vision site");
        this.site=site;
        this.projection=projection;
        this.regions=Objects.requireNonNull(regions);
    }

    public Capability capabilities() throws SQLException {
        boolean ready = projection != null && !catalog().isEmpty();
        return new Capability(ready,false,false,ready?"HELD_PLANS_ONLY":"TRUSTED_CPU_CATALOG_UNAVAILABLE");
    }

    public List<Choice> catalog() throws SQLException {
        if (projection == null) return List.of();
        var out = new ArrayList<Choice>();
        for (var row : plans.catalog(site)) {
            for (var candidate : verified(row)) {
                out.add(new Choice(candidate.pluginId, candidate.version, candidate.detectorId, candidate.profileId));
            }
        }
        return out.stream().distinct().sorted(ORDER).limit(100).toList();
    }

    public Outcome create(long owner,String idempotencyKey,Request in) throws SQLException {
        var req=validate(owner,idempotencyKey,in);
        String key=sha(site+"\n"+idempotencyKey);
        String requestSha=sha(encode(req));
        var request = new VisionPluginPlanManager.Request(req.title, req.pluginId, req.version, req.detectorId,
            req.profileId, req.regionCode, req.regionVersion);
        var outcome = plans.create(site, owner, key, requestSha, request, clock, projection == null ? null : row ->
            verified(row).stream().filter(v -> v.detectorId.equals(req.detectorId) && v.profileId.equals(req.profileId))
                .findFirst().orElseThrow(() -> refused(409, "PUBLISHED_CPU_SELECTION_UNAVAILABLE")).imageSha,
            regions::label, VisionPluginTaskPlanning::refused);
        return new Outcome(item(outcome.plan()), outcome.created());
    }

    public List<Item> list(long owner,int limit) throws SQLException {
        if(owner<1||limit<1||limit>100) throw refused(400,"INVALID_TASK_WINDOW");
        return plans.list(site, owner, limit).stream().map(VisionPluginTaskPlanning::item).toList();
    }

    public Optional<Item> detail(long owner,String task) throws SQLException {
        if(owner<1||!validId(task)||task.length()>64) return Optional.empty();
        return plans.detail(site, owner, task).map(VisionPluginTaskPlanning::item);
    }

    private static Item item(VisionPluginPlanManager.Plan plan) {
        var req = plan.request();
        var state = req.region() == null ? "WAITING_FOR_RUNTIME" : "WAITING_FOR_DEVICES";
        return new Item(plan.id(), req.title(), req.plugin(), req.version(), req.detector(), req.profile(), req.region(),
            req.regionVersion(), plan.label(), state, "NOT_STARTED");
    }

    private List<VerifiedCandidate> verified(VisionPluginPlanManager.Publication row){
        if(!match(SHA,row.zip(),64)||!match(SHA,row.manifest(),64)||!match(SHA,row.report(),64)||row.profiles()==null||row.images()==null)
            return List.of();
        var profiles=List.of(row.profiles().split(",",-1));
        var images=List.of(row.images().split(",",-1));
        var supplied=projection.load(site,row.zip(),row.manifest(),row.report());
        if(supplied==null||supplied.size()>64)return List.of();
        return supplied.stream().filter(Objects::nonNull)
            .filter(v->row.plugin().equals(v.pluginId)&&row.version().equals(v.version)&&"CPU".equals(v.accelerator)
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

    private static String encode(Request value) {
        // 历史幂等摘要包含字段顺序和两个可空区域字段，不能使用默认的按名称排序。
        var fields = new JSONObject();
        fields.put("title", value.title());
        fields.put("pluginId", value.pluginId());
        fields.put("version", value.version());
        fields.put("detectorId", value.detectorId());
        fields.put("profileId", value.profileId());
        fields.put("regionCode", value.regionCode());
        fields.put("regionVersion", value.regionVersion());
        return fields.toJSONString(JSONWriter.Feature.WriteNulls);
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
