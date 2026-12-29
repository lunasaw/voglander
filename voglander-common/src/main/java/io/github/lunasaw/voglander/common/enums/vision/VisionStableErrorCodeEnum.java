package io.github.lunasaw.voglander.common.enums.vision;

/** Machine-readable errors shared by frame execution and persistence boundaries. */
public enum VisionStableErrorCodeEnum {
    NONE,
    STALE_FENCING_TOKEN,
    STATE_VERSION_CONFLICT,
    TRANSITION_DUPLICATE,
    TRANSITION_DIGEST_CONFLICT,
    LEASE_EXPIRED,
    TASK_BLOCKED,
    FRAME_TIMEOUT,
    ASSET_NOT_READY,
    ASSET_READ_FAILED,
    INVALID_PLUGIN_OUTPUT,
    WORKER_UNAVAILABLE,
    GRAPH_REJECTED,
    RELEASE_SHA_MISMATCH,
    PLUGIN_UNAVAILABLE
}
