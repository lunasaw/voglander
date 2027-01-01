package io.github.lunasaw.voglander.service.vision.python;

import static java.nio.file.LinkOption.NOFOLLOW_LINKS;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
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
    private final LocalPythonArtifact.ModelCheck models = new LocalPythonArtifact.ModelCheck();

    // Release, task and node checks share a catalog. Only reuse a successful model read for the same file generation.
    synchronized boolean matches(VisionPythonRuntimeProperties properties, TrustedPlugin trusted) {
        try {
            var manifest = LocalPythonArtifact.inspect(properties.getManifestPath(), ".json");
            var worker = LocalPythonArtifact.inspect(properties.getWorkerScript(), ".py");
            var model = LocalPythonArtifact.inspect(properties.getModelPath(), ".pt");
            return manifestMatches(manifest.path(), trusted) && worker.digestMatches(trusted.pin().bundleSha256())
                && models.matches(model, trusted.pin().modelAssetSha256(), manifest, worker);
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
}
