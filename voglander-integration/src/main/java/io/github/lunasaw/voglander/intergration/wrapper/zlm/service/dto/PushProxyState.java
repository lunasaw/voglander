package io.github.lunasaw.voglander.intergration.wrapper.zlm.service.dto;

/** 查询指定节点的推流代理，同时核对代理所对应的源和目标。 */
public record PushProxyState(String host, String secret, String proxyKey, String app, String stream,
                             String vhost, String dstUrl) {
    @Override
    public String toString() {
        return "PushProxyState[redacted]";
    }
}
