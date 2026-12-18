package io.github.lunasaw.voglander.web.api.image.vo;

import java.util.List;

import io.github.lunasaw.voglander.web.api.image.vo.ImageCollectionVO.RegionLabel;

/** 区域采集规则的单项响应。时间为毫秒，尚未评估时 lastEvaluatedAtMs 为空。 */
public record ImageCollectionRegionRuleVO(
    String ruleId, long ownerId, String taskName, String regionCode, String regionVersion,
    List<RegionLabel> regionPath, int intervalSeconds, RuleState definitionState, long revision,
    long createdAtMs, long updatedAtMs, ExecutionState executionState, Long lastEvaluatedAtMs) {

    public enum RuleState { ENABLED, DISABLED }

    public enum ExecutionState { SCHEDULER_DISABLED, DISABLED, WAITING_FOR_DEVICES, ELIGIBLE }
}
