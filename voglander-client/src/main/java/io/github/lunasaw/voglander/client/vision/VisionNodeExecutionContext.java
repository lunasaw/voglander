package io.github.lunasaw.voglander.client.vision;

import java.time.Instant;
import java.util.Set;
import java.util.regex.Pattern;

/** Platform-owned envelope passed to a node. Sensitive infrastructure facts are intentionally absent. */
public record VisionNodeExecutionContext(String taskId, String executionId, int attempt, String frameId,
                                         Instant observedAt, Source source, Orchestration orchestration,
                                         long fencingToken, Set<String> capabilities, int frameTtlSeconds) {
    private static final Pattern ID = Pattern.compile("[A-Za-z0-9_-]{1,128}");

    public VisionNodeExecutionContext(String taskId, String executionId, int attempt, String frameId,
        Instant observedAt, Source source, Orchestration orchestration, long fencingToken, Set<String> capabilities) {
        this(taskId, executionId, attempt, frameId, observedAt, source, orchestration, fencingToken, capabilities, 900);
    }

    public VisionNodeExecutionContext {
        if (!id(taskId) || !id(executionId) || !id(frameId) || attempt < 1 || observedAt == null
            || source == null || orchestration == null || fencingToken < 1 || capabilities == null || frameTtlSeconds < 1) {
            throw new IllegalArgumentException("Invalid vision node context");
        }
        capabilities = Set.copyOf(capabilities);
    }

    public record Source(String deviceId, String channelId) {
        public Source {
            if (!id(deviceId) || !id(channelId)) throw new IllegalArgumentException("Invalid vision source");
        }
    }
    public record Orchestration(String releaseId, String graphSha256) {
        public Orchestration {
            if (!id(releaseId) || graphSha256 == null || !graphSha256.matches("[a-f0-9]{64}"))
                throw new IllegalArgumentException("Invalid orchestration facts");
        }
    }
    private static boolean id(String value) { return value != null && ID.matcher(value).matches(); }
}
