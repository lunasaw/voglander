package io.github.lunasaw.voglander.web.api.alarm.domain;

import java.util.Map;

import org.springframework.util.Assert;

/** 告警确认。旧协议要求所有字段（包括额外字段）先按 Long 绑定。 */
public record AlarmAckReq(Long id) {

    public AlarmAckReq {
        Assert.notNull(id, "告警ID不能为空");
    }

    public static AlarmAckReq from(Map<String, Long> body) {
        return new AlarmAckReq(body.get("id"));
    }
}
