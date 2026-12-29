package io.github.lunasaw.voglander.client.domain.vision;

import java.time.Instant;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.UUID;

/** Input to a state store. expectedVersion is -1 for an unconditional read-after-lease CAS. */
public record VisionStateMutationCommand(String taskId, String nodeId, String stateKey, Boolean observed,
                                         long expectedVersion, long fencingToken, String transitionKey,
                                         String transitionDigest, String eventId, String imageAssetRef,
                                         Instant observedAt) {
    public VisionStateMutationCommand {
        if (taskId == null || taskId.isBlank() || nodeId == null || nodeId.isBlank()
            || stateKey == null || stateKey.isBlank()) throw new IllegalArgumentException("state identity is required");
        if (fencingToken <= 0) throw new IllegalArgumentException("fencing token must be positive");
        if (transitionKey != null && (transitionDigest == null || transitionDigest.isBlank())) {
            throw new IllegalArgumentException("transition digest is required when transition key is present");
        }
        if (observedAt == null) observedAt = Instant.now();
    }

    /** Creates the fixed event.reporter input for the first person-presence node. */
    public static VisionStateMutationCommand person(String taskId, String nodeId, String frameId,
        Boolean hasPerson, long expectedVersion, long fencingToken, String imageAssetRef, Instant observedAt) {
        if (frameId == null || frameId.isBlank()) throw new IllegalArgumentException("frame id is required");
        // The reporter idempotency key is tied to the state version. A frame
        // retry therefore reuses the exact same event identity, while a later
        // transition gets a new version even if it uses another frame.
        String transitionKey = taskId + ":" + nodeId + ":" + expectedVersion;
        String transitionDigest = sha256(Boolean.toString(hasPerson) + "|" + imageAssetRef);
        String eventId = "ve_" + UUID.nameUUIDFromBytes(transitionKey.getBytes(StandardCharsets.UTF_8));
        return new VisionStateMutationCommand(taskId, nodeId, "personPresence", hasPerson, expectedVersion,
            fencingToken, transitionKey, transitionDigest, eventId, imageAssetRef, observedAt);
    }

    private static String sha256(String value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                .digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (java.security.NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 is required", impossible);
        }
    }
}
