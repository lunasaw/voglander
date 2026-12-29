package io.github.lunasaw.voglander.service.vision.python;

import static java.nio.file.LinkOption.NOFOLLOW_LINKS;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.Map;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONException;
import com.alibaba.fastjson2.JSONReader;

import io.github.lunasaw.voglander.service.vision.python.TrustedPythonPluginCatalog.TrustedPlugin;

/** Verifies the single configured MPS plugin. Paths never enter the published pin or the worker job. */
final class MpsPluginArtifacts {
    private static final int MAX_MANIFEST_BYTES = 16 * 1024;
    private record VerifiedModel(Artifact artifact, String sha256) { }

    private VerifiedModel verifiedModel;

    // Release, task and node checks share a catalog. Only reuse a successful model read for the same file generation.
    synchronized boolean matches(VisionPythonRuntimeProperties properties, TrustedPlugin trusted) {
        try {
            var manifest = Artifact.inspect(properties.getManifestPath(), ".json");
            var worker = Artifact.inspect(properties.getWorkerScript(), ".py");
            var model = Artifact.inspect(properties.getModelPath(), ".pt");
            var candidate = new VerifiedModel(model, trusted.pin().modelAssetSha256());
            if (!manifestMatches(manifest.path(), trusted) || !digestMatches(worker.path(), trusted.pin().bundleSha256())
                || (!candidate.equals(verifiedModel) && !digestMatches(model.path(), candidate.sha256()))) {
                return false;
            }
            if (!manifest.unchanged() || !worker.unchanged() || !model.unchanged()) return false;
            verifiedModel = model.cacheable() ? candidate : null;
            return true;
        } catch (IOException | NoSuchAlgorithmException | IllegalArgumentException | SecurityException
                 | UnsupportedOperationException | JSONException invalid) {
            // No exception text or local path crosses the catalog boundary.
            return false;
        }
    }

    private static boolean manifestMatches(Path path, TrustedPlugin trusted) throws IOException, NoSuchAlgorithmException {
        byte[] bytes;
        try (var input = Files.newInputStream(path, NOFOLLOW_LINKS)) {
            bytes = input.readNBytes(MAX_MANIFEST_BYTES + 1);
        }
        if (bytes.length > MAX_MANIFEST_BYTES || !trusted.manifestSha256().equals(
            HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)))) return false;

        var pin = trusted.pin();
        var expected = Map.of("id", pin.pluginId(), "version", pin.version(), "profile", pin.profile(),
            "bundleSha256", pin.bundleSha256(), "modelAssetSha256", pin.modelAssetSha256());
        var context = new JSONReader.Context(JSONReader.Feature.DisableReferenceDetect, JSONReader.Feature.DisableSingleQuote);
        context.setObjectSupplier(ManifestFields::new);
        context.setMaxLevel(1);
        return expected.equals(JSON.parse(bytes, context)) && JSON.isValidObject(bytes);
    }

    private static final class ManifestFields extends HashMap<String, Object> {
        @Override
        public Object put(String key, Object value) {
            if (!(value instanceof String) || containsKey(key)) throw new JSONException("invalid manifest field");
            return super.put(key, value);
        }
    }

    private static boolean digestMatches(Path path, String expected) throws IOException, NoSuchAlgorithmException {
        var sha256 = MessageDigest.getInstance("SHA-256");
        try (var input = new DigestInputStream(Files.newInputStream(path, NOFOLLOW_LINKS), sha256)) {
            input.transferTo(OutputStream.nullOutputStream());
        }
        return expected.equals(HexFormat.of().formatHex(sha256.digest()));
    }

    private record Artifact(Path path, Map<String, Object> attributes) {
        static Artifact inspect(String configured, String suffix) throws IOException {
            if (configured == null || configured.startsWith("//") || !configured.endsWith(suffix)) {
                throw new IOException("Invalid artifact location");
            }
            var path = Path.of(configured);
            if (!path.isAbsolute() || !path.normalize().equals(path)) throw new IOException("Invalid artifact path");
            return new Artifact(path, readAttributes(path));
        }

        private static Map<String, Object> readAttributes(Path path) throws IOException {
            // macOS exposes temporary directories through the system aliases /tmp and /var.
            var real = path.toRealPath();
            if (!path.equals(real) && !systemAlias(path, real)) throw new IOException("Linked artifact");
            var attributes = Files.readAttributes(path, "unix:isRegularFile,fileKey,size,lastModifiedTime,ctime", NOFOLLOW_LINKS);
            if (!Boolean.TRUE.equals(attributes.get("isRegularFile")) || (long) attributes.get("size") == 0
                || !Files.isReadable(path)) throw new IOException("Unavailable artifact");
            return attributes;
        }

        private static boolean systemAlias(Path path, Path real) {
            return (path.startsWith("/tmp") || path.startsWith("/var"))
                && Files.isSymbolicLink(path.getRoot().resolve(path.getName(0)))
                && real.equals(Path.of("/private" + path));
        }

        boolean unchanged() throws IOException {
            return attributes.equals(readAttributes(path));
        }

        boolean cacheable() {
            // ctime survives an mtime reset. Rehash if the filesystem only reports coarse timestamps.
            return attributes.get("fileKey") != null && attributes.get("ctime") instanceof FileTime changed
                && changed.toInstant().getNano() % 1_000 != 0;
        }
    }
}
