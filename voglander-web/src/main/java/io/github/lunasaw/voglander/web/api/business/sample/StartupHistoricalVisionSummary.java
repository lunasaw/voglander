package io.github.lunasaw.voglander.web.api.business.sample;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.channels.Channels;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SecureDirectoryStream;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributeView;
import java.security.KeyFactory;
import java.security.MessageDigest;
import java.security.Signature;
import java.security.spec.X509EncodedKeySpec;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Set;
import java.util.function.Predicate;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/** Optional, display-only inventory receipt. This is not a runtime or registry receipt. */
@Component
final class StartupHistoricalVisionSummary {
    private static final Path ROOT = Path.of("/var/lib/voglander/startup-vision-summary");
    private static final String REPORT = "ca08db26290c399dd1d378a27f1f3cb2a15908e31c478ef3720bf9e69ac5515f";
    private static final ObjectMapper JSON = new ObjectMapper()
        .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
        .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    private static final List<String> IDS = List.of(
        "startup-historical-vision-face-offline", "startup-historical-vision-face-online",
        "startup-historical-vision-person-offline", "startup-historical-vision-person-online"
    );
    private final Path root;
    private final Predicate<Path> readOnly;
    private final boolean enabled;
    private final String publicKey;
    private final String summaryHash;
    private final String catalogHash;
    private final long epoch;

    @Autowired
    StartupHistoricalVisionSummary(
        @Value("${voglander.startup.vision-history.enabled:false}") boolean enabled,
        @Value("${voglander.startup.vision-history.public-key-x509:}") String publicKey,
        @Value("${voglander.startup.vision-history.summary-sha256:}") String summaryHash,
        @Value("${voglander.startup.vision-history.catalog-sha256:}") String catalogHash,
        @Value("${voglander.startup.vision-history.epoch:0}") long epoch
    ) {
        this(ROOT, StartupHistoricalVisionSummary::readonlyStore, enabled, publicKey, summaryHash, catalogHash, epoch);
    }

    /** Package test seam. Neither filesystem location nor store predicate is an external setting. */
    StartupHistoricalVisionSummary(Path root, Predicate<Path> readOnly, boolean enabled,
                                   String publicKey, String summaryHash, String catalogHash, long epoch) {
        this.root = root;
        this.readOnly = readOnly;
        this.enabled = enabled;
        this.publicKey = publicKey;
        this.summaryHash = summaryHash;
        this.catalogHash = catalogHash;
        this.epoch = epoch;
    }

    static StartupHistoricalVisionSummary disabled() {
        return new StartupHistoricalVisionSummary(false, "", "", "", 0);
    }

    List<StartupSamplesController.Example> rows() {
        if (!enabled || epoch < 1 || publicKey == null || publicKey.length() > 100
            || summaryHash == null || !summaryHash.matches("[0-9a-f]{64}")
            || catalogHash == null || !catalogHash.matches("[0-9a-f]{64}") || !readOnly.test(root)) {
            return List.of();
        }
        try (var dir = Files.newDirectoryStream(root.getRoot())) {
            if (dir instanceof SecureDirectoryStream<Path> secured) {
                List<StartupSamplesController.Example> secure = descend(secured, 0);
                return secure.isEmpty() ? descendPortable() : secure;
            }
            return descendPortable();
        } catch (Exception rejected) {
            // An absent provider, corrupt index or unsupported FS must never disrupt or disclose the old examples.
            try {
                return descendPortable();
            } catch (Exception ignored) {
                return List.of();
            }
        }
    }

    /**
     * macOS temporary directories use a provider that does not expose a
     * {@link SecureDirectoryStream}. Keep the same no-link checks for the
     * portable path so a valid read-only receipt remains available there.
     */
    private List<StartupSamplesController.Example> descendPortable() throws Exception {
        Path actualRoot = root.toRealPath(LinkOption.NOFOLLOW_LINKS);
        if (!Files.isDirectory(actualRoot, LinkOption.NOFOLLOW_LINKS)) return List.of();
        byte[] raw = readPortable(actualRoot.resolve("summary.json"), 4096);
        byte[] detached = readPortable(actualRoot.resolve("summary.ed25519"), 64);
        return verify(raw, detached);
    }

    private List<StartupSamplesController.Example> descend(SecureDirectoryStream<Path> here, int step) throws Exception {
        if (step < root.getNameCount()) {
            try (var child = here.newDirectoryStream(root.getName(step), LinkOption.NOFOLLOW_LINKS)) {
                return descend(child, step + 1);
            }
        }
        byte[] raw = read(here, "summary.json", 4096);
        byte[] detached = read(here, "summary.ed25519", 64);
        return verify(raw, detached);
    }

    private List<StartupSamplesController.Example> verify(byte[] raw, byte[] detached) throws Exception {
        byte[] advertised = java.util.HexFormat.of().parseHex(summaryHash);
        if (detached.length != 64 || !MessageDigest.isEqual(advertised, MessageDigest.getInstance("SHA-256").digest(raw))) {
            return List.of();
        }
        var check = Signature.getInstance("Ed25519");
        check.initVerify(KeyFactory.getInstance("Ed25519").generatePublic(
            new X509EncodedKeySpec(Base64.getDecoder().decode(publicKey))));
        check.update(raw);
        if (!check.verify(detached)) return List.of();
        return project(raw);
    }

    private static byte[] readPortable(Path file, int max) throws IOException {
        if (Files.isSymbolicLink(file) || !Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("invalid summary envelope");
        }
        var attributes = Files.readAttributes(file, java.nio.file.attribute.BasicFileAttributes.class,
            LinkOption.NOFOLLOW_LINKS);
        if (attributes.size() < 1 || attributes.size() > max) throw new IOException("invalid summary envelope");
        Path actual = file.toRealPath(LinkOption.NOFOLLOW_LINKS);
        if (!actual.equals(file.toAbsolutePath().normalize())) throw new IOException("invalid summary envelope");
        byte[] data = Files.readAllBytes(actual);
        if (data.length != attributes.size()) throw new IOException("invalid summary envelope");
        return data;
    }

    private List<StartupSamplesController.Example> project(byte[] raw) throws IOException {
        var doc = JSON.readTree(raw);
        if (doc == null || !doc.isObject() || doc.size() != 6 || !doc.path("schema").isInt()
            || doc.path("schema").intValue() != 1 || !doc.path("epoch").isIntegralNumber()
            || !doc.path("epoch").canConvertToLong() || doc.path("epoch").longValue() != epoch
            || !"historical-synthetic-only".equals(doc.path("purpose").textValue())
            || !catalogHash.equals(doc.path("catalogSha256").textValue())
            || !REPORT.equals(doc.path("reportSha256").textValue())
            || !doc.path("rows").isArray() || doc.path("rows").size() != IDS.size()) return List.of();
        var out = new ArrayList<StartupSamplesController.Example>();
        for (int i = 0; i < IDS.size(); i++) {
            var row = doc.path("rows").get(i);
            String id = IDS.get(i);
            if (!row.isObject() || row.size() != 2 || !id.equals(row.path("id").textValue())) return List.of();
            String status = row.path("status").asText("");
            if (!List.of("AVAILABLE", "ABSENT").contains(status)) return List.of();
            String format = id.endsWith("-online") ? "模拟流历史样例" : "离线录像样例";
            out.add(new StartupSamplesController.Example(id, "VISION",
                id.contains("-face-") ? "虚构面部类别" : "虚构人形类别", format,
                "AVAILABLE".equals(status) ? "已核验历史素材" : "缺少历史素材",
                "历史合成示例，只展示摘要；未启用运行，也不代表插件已发布。"));
        }
        return List.copyOf(out);
    }

    private static byte[] read(SecureDirectoryStream<Path> dir, String name, int max) throws IOException {
        var leaf = Path.of(name);
        var a = dir.getFileAttributeView(leaf, BasicFileAttributeView.class, LinkOption.NOFOLLOW_LINKS).readAttributes();
        if (!a.isRegularFile() || a.size() < 1 || a.size() > max) throw new IOException("invalid summary envelope");
        try (var ch = dir.newByteChannel(leaf, Set.of(StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS));
             var in = Channels.newInputStream(ch)) {
            byte[] data = in.readNBytes(max + 1);
            if (data.length != a.size()) throw new IOException("invalid summary envelope");
            return data;
        }
    }

    private static boolean readonlyStore(Path path) {
        try {
            return Files.getFileStore(path).isReadOnly();
        } catch (IOException | RuntimeException ignored) {
            return false;
        }
    }
}
