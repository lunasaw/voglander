package io.github.lunasaw.voglander.repository.entity;

import lombok.Data;

@Data
public class RecordingRunDO {
    private String runId;
    private Long planId;
    private Long startedAt;
    private String liveId;
    private String acquisition;
    private String nodeId;
    private Long nodePk;
    private String streamName;
    private Integer proxyOwned;
    private Long closedAt;
}
