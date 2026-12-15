package io.github.lunasaw.voglander.repository.domain;

import io.github.lunasaw.voglander.repository.entity.PushProxyDO;
import lombok.Getter;
import lombok.Setter;

/** 只供状态核实使用，常规查询和写入继续使用 PushProxyDO。 */
@Getter
@Setter
public final class PushProxySyncRow extends PushProxyDO {
    private String insertToken;
    private String rawCreateTime;
    private String rawUpdateTime;
}
