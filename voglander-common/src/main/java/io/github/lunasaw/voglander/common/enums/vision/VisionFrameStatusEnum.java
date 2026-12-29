package io.github.lunasaw.voglander.common.enums.vision;

/** Lifecycle statuses used by bounded frame attempts and durable checkpoints. */
public enum VisionFrameStatusEnum {
    CREATED,
    RUNNING,
    IN_PROGRESS,
    READY,
    COMPLETED,
    SKIPPED,
    FAILED,
    CANCELLED
}
