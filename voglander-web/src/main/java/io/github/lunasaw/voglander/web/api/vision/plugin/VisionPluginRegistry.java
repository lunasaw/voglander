package io.github.lunasaw.voglander.web.api.vision.plugin;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.regex.Pattern;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

@Service
@ConditionalOnProperty(name = "voglander.vision-plugins.enabled", havingValue = "true")
public class VisionPluginRegistry {
    private static final Pattern PLUGIN = Pattern.compile("[a-z0-9]+(?:[.-][a-z0-9]+){1,9}");
    private static final Pattern VERSION = Pattern.compile("(?:0|[1-9][0-9]{0,7})(?:\\.(?:0|[1-9][0-9]{0,7})){2}");
    private static final Pattern TAG = Pattern.compile("[a-z0-9][a-z0-9.-]{0,47}");
    private static final Pattern OPAQUE = Pattern.compile("[a-z0-9_-]{1,96}");
    private static final Pattern DIGEST = Pattern.compile("[0-9a-f]{64}");

    // Implementations are trusted platform beans backed by authenticated, verified receipts.
    // No inbound HTTP endpoint accepts these receipt payloads or writes their contents.
    public interface TrustedIntake { ImportReceipt find(String site, String uploadRef); }
    public interface TrustedWorkerEvidence { WorkerReceipt find(String site, String reportRef); }
    public record ImportReceipt(String site, String pluginId, String version, String zipSha256, String manifestSha256,
        List<String> profiles) {}
    public record WorkerReceipt(String site, String pluginId, String version, String zipSha256, String manifestSha256,
        String stage, String reportSha256, Map<String,String> imageSha256ByProfile) {}
    public record Item(String pluginId, String version, String zipSha256, String manifestSha256, List<String> profiles,
        String state, long revision, @com.fasterxml.jackson.annotation.JsonFormat(shape = com.fasterxml.jackson.annotation.JsonFormat.Shape.STRING) Instant updatedAt) {}

    private final VisionPluginStore store;
    private final TrustedIntake intake;
    private final TrustedWorkerEvidence evidence;
    private final String site;

    @Autowired
    public VisionPluginRegistry(VisionPluginStore store, ObjectProvider<TrustedIntake> intake,
        ObjectProvider<TrustedWorkerEvidence> evidence, @Value("${voglander.vision-plugins.site-key:single-site}") String site) {
        this(store, intake.getIfAvailable(), evidence.getIfAvailable(), site);
    }

    VisionPluginRegistry(VisionPluginStore store, TrustedIntake intake, TrustedWorkerEvidence evidence, String site) {
        if (!valid(OPAQUE,site)) throw new IllegalArgumentException("Invalid vision plugin site key");
        this.store = store;
        this.intake = intake;
        this.evidence = evidence;
        this.site = site;
    }

    public List<Item> list() {
        return database(() -> store.list(site).stream().map(VisionPluginStore.Row::item).toList());
    }

    public Item read(String pluginId, String version) {
        return database(() -> require(pluginId,version).item());
    }

    public Item register(String requestKey, String uploadRef, String zipSha256) {
        opaque(requestKey); opaque(uploadRef); digest(zipSha256);
        return database(() -> {
            var known = store.byRequest(site,requestKey);
            if (known != null) return replay(known,uploadRef,zipSha256);
            if (intake == null) throw fail(HttpStatus.SERVICE_UNAVAILABLE, "尚未配置可信制品接收服务");
            var receipt = intake.find(site, uploadRef);
            if (receipt == null || !site.equals(receipt.site()) || !zipSha256.equals(receipt.zipSha256())) {
                throw fail(HttpStatus.BAD_REQUEST, "制品未审核或摘要不匹配");
            }
            key(receipt.pluginId(), receipt.version()); digest(receipt.manifestSha256());
            String expected = profiles(receipt.profiles());
            var previous = store.find(site,receipt.pluginId(),receipt.version());
            if (previous != null) {
                // A concurrent write may win after byRequest() missed but before find() reads the version.
                if (requestKey.equals(previous.requestKey())) return replay(previous,uploadRef,zipSha256);
                throw conflict();
            }
            var row = new VisionPluginStore.Row(site,receipt.pluginId(),receipt.version(),zipSha256,receipt.manifestSha256(),
                expected,requestKey,uploadRef,"UPLOADED",0,System.currentTimeMillis(),null,null);
            try {
                store.insert(row);
                return row.item();
            } catch (DataAccessException insertFailure) {
                // SQLite drivers do not consistently translate unique violations to DuplicateKeyException.
                var winning = store.byRequest(site,requestKey);
                if (winning != null) return replay(winning,uploadRef,zipSha256);
                var existing = store.find(site,receipt.pluginId(),receipt.version());
                if (existing != null) {
                    if (requestKey.equals(existing.requestKey())) return replay(existing,uploadRef,zipSha256);
                    throw conflict();
                }
                throw insertFailure;
            }
        });
    }

    // Internal handoff only: resolve the opaque reportRef through the trusted worker evidence provider.
    Item advanceTrusted(String pluginId, String version, String reportRef, long expected) {
        opaque(reportRef); versionNumber(expected);
        return database(() -> {
            var current = require(pluginId,version);
            if (evidence == null) throw fail(HttpStatus.SERVICE_UNAVAILABLE, "尚未配置可信自检服务");
            var proof = evidence.find(site,reportRef);
            if (proof == null || !site.equals(proof.site()) || !pluginId.equals(proof.pluginId())
                || !version.equals(proof.version()) || !current.zipSha().equals(proof.zipSha256())
                || !current.manifestSha().equals(proof.manifestSha256())) throw invalidProof();
            digest(proof.reportSha256());
            String stage = proof.stage();
            if (stage == null) throw invalidProof();
            final String prior = switch (stage) {
                case "VERIFIED" -> "UPLOADED";
                case "BUILT" -> "VERIFIED";
                case "SELF_TESTED" -> "BUILT";
                default -> throw invalidProof();
            };
            Map<String,String> images = proof.imageSha256ByProfile();
            if (images == null) throw invalidProof();
            String imageSet = null;
            if ("VERIFIED".equals(stage)) {
                if (!images.isEmpty()) throw invalidProof();
            } else {
                if (!String.join(",",new TreeSet<>(images.keySet())).equals(current.profiles())) throw invalidProof();
                var ordered = new TreeMap<>(images);
                ordered.values().forEach(VisionPluginRegistry::digest);
                imageSet = ordered.entrySet().stream().map(i -> i.getKey() + "=" + i.getValue())
                    .collect(java.util.stream.Collectors.joining(","));
                if ("SELF_TESTED".equals(stage) && !Objects.equals(current.imageSet(), imageSet)) throw invalidProof();
            }
            if (stage.equals(current.state()) && current.revision()==expected+1
                && proof.reportSha256().equals(current.evidenceSha()) && Objects.equals(imageSet,current.imageSet())) return current.item();
            if (!prior.equals(current.state()) || current.revision()!=expected) throw conflict();
            return change(current,stage,expected,proof.reportSha256(),imageSet);
        });
    }

    public Item approve(String pluginId, String version, long expected) { return adminTransition(pluginId,version,expected,"SELF_TESTED","APPROVED"); }
    public Item publish(String pluginId, String version, long expected) { return adminTransition(pluginId,version,expected,"APPROVED","PUBLISHED"); }
    public Item revoke(String pluginId, String version, long expected) { return adminTransition(pluginId,version,expected,"PUBLISHED","REVOKED"); }

    /** Future task planning uses this lookup, never an unfiltered version lookup. */
    public Item findPublished(String pluginId, String version) {
        key(pluginId,version);
        return database(() -> {
            var row = store.find(site,pluginId,version);
            return row == null || !"PUBLISHED".equals(row.state()) ? null : row.item();
        });
    }

    private Item adminTransition(String pluginId,String version,long expected,String prior,String next) {
        versionNumber(expected);
        return database(() -> {
            var current = require(pluginId,version);
            if (next.equals(current.state()) && current.revision()==expected+1) return current.item();
            if (!prior.equals(current.state()) || current.revision()!=expected || current.imageSet()==null || current.evidenceSha()==null) {
                throw conflict();
            }
            return change(current,next,expected,current.evidenceSha(),current.imageSet());
        });
    }

    private Item change(VisionPluginStore.Row current,String next,long expected,String report,String images) {
        long now = System.currentTimeMillis();
        if (store.transition(current,next,expected,now,report,images)) return current.updated(next,now,report,images).item();
        var winner = store.find(site,current.pluginId(),current.version());
        if (winner != null && winner.revision()==expected+1 && next.equals(winner.state())
            && Objects.equals(report,winner.evidenceSha()) && Objects.equals(images,winner.imageSet())) return winner.item();
        throw conflict();
    }

    private Item replay(VisionPluginStore.Row current,String uploadRef,String zipSha256) {
        if (uploadRef.equals(current.uploadRef()) && zipSha256.equals(current.zipSha())) return current.item();
        throw conflict();
    }
    private VisionPluginStore.Row require(String pluginId,String version) {
        key(pluginId,version);
        var row = store.find(site,pluginId,version);
        if (row == null) throw fail(HttpStatus.NOT_FOUND,"未找到插件版本");
        return row;
    }
    private static void key(String pluginId,String version) {
        if (pluginId==null || pluginId.length()>96 || !valid(PLUGIN,pluginId) || !valid(VERSION,version)) throw invalid();
    }
    private static String profiles(List<String> profiles) {
        if (profiles==null || profiles.isEmpty() || profiles.size()>12) throw invalid();
        var sorted = new TreeSet<String>();
        for (String name : profiles) if (!valid(TAG,name) || !sorted.add(name)) throw invalid();
        return String.join(",",sorted);
    }
    private static void versionNumber(long number) { if(number<0 || number==Long.MAX_VALUE) throw invalid(); }
    private static void opaque(String value) { if(!valid(OPAQUE,value)) throw invalid(); }
    private static void digest(String value) { if(!valid(DIGEST,value)) throw invalid(); }
    private static boolean valid(Pattern pattern,String value) { return value!=null && pattern.matcher(value).matches(); }
    private static ResponseStatusException conflict() { return fail(HttpStatus.CONFLICT,"版本已存在、状态或修订冲突"); }
    private static ResponseStatusException invalidProof() { return fail(HttpStatus.BAD_REQUEST,"可信自检证据与插件版本或运行组合不匹配"); }
    private static ResponseStatusException invalid() { return fail(HttpStatus.BAD_REQUEST,"插件资源或请求参数不合法"); }
    private static ResponseStatusException fail(HttpStatus code,String message) { return new ResponseStatusException(code,message); }
    private static <T> T database(java.util.function.Supplier<T> work) {
        try { return work.get(); }
        catch (DataAccessException failure) { throw fail(HttpStatus.SERVICE_UNAVAILABLE,"插件版本存储暂不可用"); }
    }
}
