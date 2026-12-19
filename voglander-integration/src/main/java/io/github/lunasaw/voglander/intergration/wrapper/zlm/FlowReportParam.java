package io.github.lunasaw.voglander.intergration.wrapper.zlm;

import com.alibaba.fastjson2.annotation.JSONField;
import com.alibaba.fastjson2.annotation.JSONType;
import io.github.lunasaw.voglander.common.event.ZlmFlowReport;
import io.github.lunasaw.zlm.hook.param.OnFlowReportHookParam;

/**
 * The SDK serializes the bound object on dispatch and on failure. Leave its bean fields empty
 * and carry only the private observation to its existing async callback.
 */
@JSONType(ignores = {"duration", "player", "port", "totalBytes"})
public final class FlowReportParam extends OnFlowReportHookParam {
    @JSONField(serialize = false)
    private final ZlmFlowReport report;

    public FlowReportParam(ZlmFlowReport report) {
        this.report = report;
    }

    public ZlmFlowReport report() {
        return report;
    }
}
