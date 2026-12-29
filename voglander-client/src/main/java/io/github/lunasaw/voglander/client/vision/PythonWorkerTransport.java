package io.github.lunasaw.voglander.client.vision;

import java.time.Duration;
import java.util.Map;

/** Controlled local transport to a long-lived Python worker. */
public interface PythonWorkerTransport {
    PythonWorkerResponse execute(PythonWorkerJob job, Duration timeout);

    /** A blocking local transport polls this host callback while waiting for a reply. */
    default PythonWorkerResponse execute(PythonWorkerJob job, Duration timeout, Runnable checkActive) {
        return execute(job, timeout);
    }

    record PythonWorkerJob(String jobId, VisionNodeExecutionContext context, PluginPin plugin,
                           String imageAssetRef, ImageAccessGrant grant, Map<String, Object> params,
                           long deadlineEpochMillis) {
        public PythonWorkerJob {
            if (jobId == null || jobId.isBlank() || context == null || plugin == null
                || imageAssetRef == null || grant == null || params == null || deadlineEpochMillis < 1) {
                throw new IllegalArgumentException("Invalid Python worker job");
            }
            params = Map.copyOf(params);
            if (!imageAssetRef.equals(grant.imageAssetRef())) throw new IllegalArgumentException("Grant asset mismatch");
        }
    }
    record PluginPin(String pluginId, String pluginInstanceId, String version, String bundleSha256,
                     String profile, String modelAssetId, String modelAssetSha256) {
        public PluginPin {
            if (blank(pluginId) || blank(pluginInstanceId) || blank(version) || !sha(bundleSha256)
                || blank(profile) || blank(modelAssetId) || !sha(modelAssetSha256)) {
                throw new IllegalArgumentException("Invalid plugin pin");
            }
        }
        private static boolean blank(String value) { return value == null || value.isBlank() || value.length() > 128; }
        private static boolean sha(String value) { return value != null && value.matches("[a-f0-9]{64}"); }
    }
    record PythonWorkerResponse(boolean succeeded, Map<String, Object> output, String errorCode, String diagnostic) {
        public PythonWorkerResponse {
            output = output == null ? Map.of() : Map.copyOf(output);
        }
        public static PythonWorkerResponse success(Map<String, ?> output) {
            return new PythonWorkerResponse(true, output == null ? Map.of() : Map.copyOf(output), null, null);
        }
        public static PythonWorkerResponse failure(String code, String diagnostic) {
            return new PythonWorkerResponse(false, Map.of(), code, diagnostic);
        }
    }
}
