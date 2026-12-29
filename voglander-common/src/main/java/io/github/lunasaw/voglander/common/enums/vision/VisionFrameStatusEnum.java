package io.github.lunasaw.voglander.common.enums.vision;

/** Lifecycle of one bounded vision frame attempt. */
public enum VisionFrameStatusEnum {
    CREATED,
    RUNNING,
    COMPLETED,
    SKIPPED,
    FAILED
}
