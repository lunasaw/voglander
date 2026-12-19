package io.github.lunasaw.voglander.repository.entity;

import lombok.Getter;
import lombok.Setter;

/** Immutable media identity and mutable protection state. Paths are always relative to a configured mount. */
@Getter
@Setter
public class RecordingArchiveDO {
    private String segmentKey;
    private String nodeId;
    private long nodePk;
    private String deviceId;
    private String channelId;
    private String app;
    private String stream;
    private String dayName;
    private String fileName;
    private long startedAt;
    private long closedAt;
    private long byteCount;
    private String fingerprint;
    private long protectedUntil;
    private String state;
}
