package io.github.lunasaw.voglander.client.domain.vision;

import java.time.Instant;

/** Immutable read model for one task/node/logical state key. */
public record VisionPipelineState(String taskId, String nodeId, String stateKey, String valueJson,
                                  String valueSha256, long version, Instant lastObservedAt,
                                  Instant lastTransitionAt, String lastEventId, long fencingToken) {
    public static VisionPipelineState unknown(String taskId, String nodeId, String stateKey) {
        return new VisionPipelineState(taskId, nodeId, stateKey, "null", sha256("null"), 0,
            null, null, null, 0);
    }

    public static String sha256(String value) {
        try {
            var digest = java.security.MessageDigest.getInstance("SHA-256");
            byte[] bytes = digest.digest(value.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            var out = new StringBuilder(64);
            for (byte b : bytes) out.append(String.format("%02x", b));
            return out.toString();
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is required", e);
        }
    }
}
