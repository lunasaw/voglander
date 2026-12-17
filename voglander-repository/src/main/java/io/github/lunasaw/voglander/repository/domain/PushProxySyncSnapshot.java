package io.github.lunasaw.voglander.repository.domain;

import io.github.lunasaw.voglander.repository.entity.PushProxyDO;

/** 远端响应必须与本地代理快照及查询时的节点配置一致。 */
public record PushProxySyncSnapshot(PushProxySyncRow row, PushProxyDO filter, Long nodeId, String host, String secret) {
    @Override
    public String toString() {
        return "PushProxySyncSnapshot[redacted]";
    }
}
