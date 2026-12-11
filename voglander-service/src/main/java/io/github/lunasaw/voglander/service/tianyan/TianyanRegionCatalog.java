package io.github.lunasaw.voglander.service.tianyan;

import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.StreamReadConstraints;
import com.fasterxml.jackson.core.StreamReadFeature;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.core.io.ClassPathResource;

/** Read-only, operator-supplied region directory. It never grants device or task capabilities. */
@Component
public final class TianyanRegionCatalog {
    private static final String SEED_VERSION = "offline-seed-v1";
    private static final String SEED_COVERAGE_REVISION = "offline-seed-v1-coverage-r2";
    private static final int MAX_BYTES=4*1024*1024, MAX_ROWS=12_000;
    // Matches the persisted task column in SQLite, MySQL and PostgreSQL.
    private static final int MAX_VERSION_LENGTH=32;
    private static final Set<String> TYPES=Set.of("PROVINCE","CITY","DISTRICT");
    private static final ObjectMapper JSON=new ObjectMapper(JsonFactory.builder()
        .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
        .streamReadConstraints(StreamReadConstraints.builder().maxNestingDepth(8).maxStringLength(512).build())
        .build()).enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);

    private record Node(String code,String parent,String level,String label,boolean directDistricts) {}
    private record Catalog(String version,String digest,List<TianyanCatalog.Region> regions) {}
    private final Catalog catalog;
    private final String reviewStatus;
    private final Map<String,TianyanCatalog.Region> byCode;
    private final Map<String,List<TianyanCatalog.Region>> byParent;

    @Autowired
    public TianyanRegionCatalog(@Value("${voglander.tianyan.region-catalog-enabled:false}") boolean enabled,
        @Value("${voglander.tianyan.region-catalog-file:}") String path,
        @Value("${voglander.tianyan.region-catalog-version:}") String version,
        @Value("${voglander.tianyan.region-catalog-sha256:}") String hash,
        @Value("${voglander.tianyan.region-catalog-seed-enabled:true}") boolean seedEnabled,
        @Value("${voglander.tianyan.region-catalog-reviewed-source:}") String reviewedSource,
        @Value("${voglander.tianyan.region-catalog-site-use-evidence:}") String siteUseEvidence,
        @Value("${voglander.tianyan.region-catalog-review-required:false}") boolean reviewRequired) {
        this(configuredCatalog(enabled, seedEnabled, reviewRequired, path, version, hash, reviewedSource, siteUseEvidence),
            reviewRequired ? "SITE_EVIDENCE_BOUND" : enabled ? "UNREVIEWED_LOCAL" : "BUILT_IN");
    }

    private static Catalog configuredCatalog(boolean enabled, boolean seedEnabled, boolean reviewRequired,
        String path, String version, String hash, String reviewedSource, String siteUseEvidence) {
        if (reviewRequired) {
            require(enabled && !reviewedSource.isBlank() && !siteUseEvidence.isBlank() && !hash.isBlank(),
                "review-required mode needs an external catalog, source, evidence and digest");
        }
        return enabled ? load(path, version, hash, reviewedSource, siteUseEvidence) : seedEnabled ? seed() : fixture();
    }

    public TianyanRegionCatalog(boolean enabled, String path, String version, String hash, boolean seedEnabled) {
        this(enabled, path, version, hash, seedEnabled, "", "", false);
    }

    public TianyanRegionCatalog(boolean enabled, String path, String version, String hash) {
        this(enabled,path,version,hash,false);
    }

    String reviewStatus() { return reviewStatus; }

    private TianyanRegionCatalog(Catalog catalog, String reviewStatus) {
        this.reviewStatus = reviewStatus;
        this.catalog=catalog;
        Map<String,TianyanCatalog.Region> codes=new HashMap<>();
        Map<String,List<TianyanCatalog.Region>> children=new HashMap<>();
        for(var entry:catalog.regions()) {
            codes.put(entry.code(),entry);
            children.computeIfAbsent(entry.parentCode()==null?"":entry.parentCode(),k->new ArrayList<>()).add(entry);
        }
        children.replaceAll((k,v)->v.stream().sorted(java.util.Comparator.comparing(TianyanCatalog.Region::code)).toList());
        byCode=Map.copyOf(codes);
        byParent=Map.copyOf(children);
    }

    static TianyanRegionCatalog builtIn() {return new TianyanRegionCatalog(fixture(), "BUILT_IN");}
    private static Catalog fixture() {return new Catalog(TianyanCatalog.VERSION,"",TianyanCatalog.REGIONS);}

    /** Read-only directory view for other domains; no actors or fixture cameras. */
    public record AdministrativeRegion(String code,String parentCode,String level,String label,boolean hasChildren) {}

    public AdministrativeRegion administrativeRegion(String code) {
        var row=region(code);
        return row==null?null:directoryRow(row);
    }

    public List<AdministrativeRegion> administrativeChildren(String parent) {
        return children(parent).stream().map(TianyanRegionCatalog::directoryRow).toList();
    }

    public List<String> administrativeLineage(String code) {
        var result=new ArrayList<String>();
        for(var entry=region(code);entry!=null;entry=region(entry.parentCode())) result.add(entry.code());
        return List.copyOf(result);
    }

    public List<AdministrativeRegion> administrativeSearch(String needle, Set<String> codes, int limit) {
        return byCode.values().stream()
            .filter(row -> codes == null ? row.code().contains(needle) || row.label().contains(needle) : codes.contains(row.code()))
            .sorted(java.util.Comparator.comparing((TianyanCatalog.Region row) -> !row.code().equals(needle) && !row.label().equals(needle))
                .thenComparing(TianyanCatalog.Region::code))
            .limit(limit).map(TianyanRegionCatalog::directoryRow).toList();
    }

    public record RegionLabel(String code, String label) {}

    public List<RegionLabel> administrativePath(String code) {
        var path = new ArrayList<RegionLabel>();
        for (var row = region(code); row != null; row = region(row.parentCode())) {
            path.add(new RegionLabel(row.code(), row.label()));
        }
        java.util.Collections.reverse(path);
        return List.copyOf(path);
    }

    private static AdministrativeRegion directoryRow(TianyanCatalog.Region row) {
        return new AdministrativeRegion(row.code(),row.parentCode(),row.level(),row.label(),row.hasChildren());
    }

    /** Derived from the loaded bytes and mode, never from a request or a file path. */
    public String bindingIdentity() {
        return reviewStatus + ":" + catalog.version() + ":" + catalog.digest();
    }

    public boolean hasReservedFixtureVersion() { return TianyanCatalog.VERSION.equals(version()); }

    public String version() {return catalog.version();}
    TianyanCatalog.Region region(String code) {return code==null?null:byCode.get(code);}
    List<TianyanCatalog.Region> children(String parent) {return byParent.getOrDefault(parent==null?"":parent,List.of());}
    String cursorScope(String scope) {
        return catalog.digest().isEmpty()?scope:"region-catalog:"+version()+":"+catalog.digest()+":"+scope;
    }

    boolean within(String scope,String code) {
        for(var entry=region(code);entry!=null;entry=region(entry.parentCode())) {
            if(scope==null||scope.equals(entry.code())) return true;
        }
        return false;
    }

    String bucket(String parent,String code) {
        var entry=region(code);
        if(entry==null) return null;
        while(entry.parentCode()!=null&&!entry.code().equals(parent)&&!entry.parentCode().equals(parent))
            entry=region(entry.parentCode());
        return entry.code();
    }

    private static Catalog seed() {
        var base=embeddedSeed(SEED_VERSION,
            "7d5371bc4b3e9017c24584faa476b99ae96dad7e1bec941e3e0b5095c9e5604e");
        var expanded=embeddedSeed(SEED_COVERAGE_REVISION,
            "64a36cf2dda9771a8fe30a0812f0b5ae0c3319274cf7a7983afed9a85d4d8d8f");
        Map<String,TianyanCatalog.Region> expandedCodes=new HashMap<>();
        expanded.regions().forEach(row -> expandedCodes.put(row.code(),row));
        for(var previous:base.regions()) {
            var row=expandedCodes.get(previous.code());
            require(row!=null&&row.level().equals(previous.level())&&row.label().equals(previous.label())&&
                java.util.Objects.equals(row.parentCode(),previous.parentCode()),"non-additive embedded coverage update");
        }
        // Existing tasks and device bindings key off this namespace. The coverage digest still invalidates
        // cursors based on the earlier narrower result set; no task or binding record is rewritten.
        return new Catalog(base.version(),expanded.digest(),expanded.regions());
    }

    private static Catalog embeddedSeed(String resourceVersion,String hash) {
        try (var input = new ClassPathResource("tianyan/regions/"+resourceVersion+".json").getInputStream()) {
            return decode(input.readNBytes(MAX_BYTES + 1),resourceVersion,hash,"","");
        } catch (InvalidCatalog invalid) {
            throw invalid;
        } catch (Exception invalid) {
            throw new InvalidCatalog("unreadable embedded seed");
        }
    }

    private static Catalog load(String location,String expectedVersion,String expectedHash, String reviewedSource, String siteUseEvidence) {
        require(!location.isBlank()&&versionSyntax(expectedVersion)&&
            (expectedHash.isEmpty()||expectedHash.matches("[a-fA-F0-9]{64}")),"configuration");
        try {
            Path path=Path.of(location);
            require(path.isAbsolute()&&Files.isRegularFile(path,LinkOption.NOFOLLOW_LINKS),"regular file");
            byte[] bytes;
            try(var input=Files.newInputStream(path,LinkOption.NOFOLLOW_LINKS)) {
                bytes=input.readNBytes(MAX_BYTES+1);
            }
            return decode(bytes,expectedVersion,expectedHash,reviewedSource,siteUseEvidence);
        } catch(InvalidCatalog invalid) {
            throw invalid;
        } catch(Exception invalid) {
            // Don't echo paths, file contents, URI credentials, or parser snippets into startup logs.
            throw new InvalidCatalog("unreadable or malformed file");
        }
    }

    private static Catalog decode(byte[] bytes, String expectedVersion, String expectedHash, String reviewedSource, String siteUseEvidence) throws Exception {
        require(bytes.length>0&&bytes.length<=MAX_BYTES,"file limit");
        String hash=HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        require(expectedHash.isEmpty()||hash.equalsIgnoreCase(expectedHash),"SHA-256 mismatch");
        // Enforce UTF-8 and reject invalid byte sequences before interpreting any fields.
        String utf8=java.nio.charset.StandardCharsets.UTF_8.newDecoder()
            .decode(java.nio.ByteBuffer.wrap(bytes)).toString();
        JsonNode root=JSON.readTree(utf8);
        shape(root,Set.of("version","asOf","publicationUri","reuseReference","regions"),Set.of());
        String version=text(root,"version",MAX_VERSION_LENGTH);
        require(expectedVersion.equals(version),"version mismatch");
        String date=text(root,"asOf",10);
        require(date.matches("[0-9]{4}-[0-9]{2}-[0-9]{2}")&&!LocalDate.parse(date).isBefore(LocalDate.of(1900,1,1))
            &&!LocalDate.parse(date).isAfter(LocalDate.now(java.time.Clock.systemUTC())),"as-of date");
        https(root,"publicationUri");
        https(root,"reuseReference");
        if (!reviewedSource.isEmpty() || !siteUseEvidence.isEmpty()) {
            require(!expectedHash.isEmpty() && !reviewedSource.isBlank() && !siteUseEvidence.isBlank(),
                "reviewed import requires source, digest and site-use evidence");
            require(reviewedSource.equals(root.get("publicationUri").textValue()), "reviewed source mismatch");
            require(siteUseEvidence.equals(root.get("reuseReference").textValue()), "site-use evidence mismatch");
        }
        return new Catalog(version,hash,parseRegions(root.get("regions")));
    }

    private static List<TianyanCatalog.Region> parseRegions(JsonNode values) {
        require(values!=null&&values.isArray()&&values.size()>0&&values.size()<=MAX_ROWS,"region count");
        Map<String,Node> entries=new HashMap<>();
        for(JsonNode value:values) {
            shape(value,Set.of("code","parentCode","level","label"),Set.of("municipality","directDistricts"));
            String code=code(value,"code");
            String parent=value.get("parentCode").isNull()?null:code(value,"parentCode");
            String level=text(value,"level",12);
            require(TYPES.contains(level),"region level");
            boolean municipality=provinceFlag(value,level,"municipality");
            boolean directDistricts=provinceFlag(value,level,"directDistricts");
            var entry=new Node(code,parent,level,text(value,"label",80),municipality||directDistricts);
            require(entries.putIfAbsent(code,entry)==null,"duplicate region code");
        }
        Set<String> parents=new HashSet<>();
        for(var node:entries.values()) {
            Node parent=node.parent()==null?null:entries.get(node.parent());
            boolean valid=switch(node.level()) {
                case "PROVINCE" -> node.parent()==null;
                case "CITY" -> parent!=null&&"PROVINCE".equals(parent.level());
                case "DISTRICT" -> parent!=null&&("CITY".equals(parent.level())||
                    ("PROVINCE".equals(parent.level())&&parent.directDistricts()));
                default -> false;
            };
            require(valid,"missing or invalid parent");
            if(node.parent()!=null) parents.add(node.parent());
        }
        for(var fixture:TianyanCatalog.REGIONS) {
            Node pinned=entries.get(fixture.code());
            require(pinned!=null&&pinned.level().equals(fixture.level())&&
                java.util.Objects.equals(pinned.parent(),fixture.parentCode()),"synthetic fixture topology mismatch");
        }
        return entries.values().stream().map(node->new TianyanCatalog.Region(
            node.code(),node.parent(),node.level(),node.label(),parents.contains(node.code()))).toList();
    }

    private static boolean provinceFlag(JsonNode row,String level,String field) {
        if(!row.has(field)) return false;
        require(row.get(field).isBoolean()&&"PROVINCE".equals(level),"invalid province hierarchy flag");
        return row.get(field).asBoolean();
    }

    private static void shape(JsonNode object,Set<String> required,Set<String> optional) {
        require(object!=null&&object.isObject(),"object shape");
        var names=new HashSet<String>();
        object.fieldNames().forEachRemaining(names::add);
        require(names.containsAll(required)&&names.stream().allMatch(k->required.contains(k)||optional.contains(k)),"object fields");
    }

    private static String code(JsonNode object,String key) {
        String code=text(object,key,6);
        require(code.matches("[0-9]{6}"),"administrative code");
        return code;
    }

    private static String text(JsonNode object,String key,int max) {
        JsonNode value=object.get(key);
        require(value!=null&&value.isTextual(),"text field");
        String text=value.textValue();
        require(!text.isBlank()&&text.equals(text.strip())&&text.length()<=max&&
            text.codePoints().noneMatch(c->Character.isISOControl(c)||Character.getType(c)==Character.FORMAT
                ||Character.getType(c)==Character.SURROGATE),"text limits");
        return text;
    }

    private static void https(JsonNode object,String key) {
        URI uri=URI.create(text(object,key,512));
        require("https".equalsIgnoreCase(uri.getScheme())&&uri.getHost()!=null&&uri.getUserInfo()==null,"provenance URI");
    }

    private static boolean versionSyntax(String version) {
        return !TianyanCatalog.VERSION.equals(version)&&version.length()<=MAX_VERSION_LENGTH
            &&version.matches("[A-Za-z0-9][A-Za-z0-9._-]*");
    }

    private static void require(boolean valid,String why) {if(!valid) throw new InvalidCatalog(why);}
    private static final class InvalidCatalog extends IllegalArgumentException {
        private InvalidCatalog(String why) {super("Invalid Tianyan region catalogue: "+why);}
    }
}
