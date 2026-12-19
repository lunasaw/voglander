package io.github.lunasaw.voglander.intergration.wrapper.iptv;

public final class IptvApiConnectionException extends IptvApiException {
    IptvApiConnectionException() {
        super(-2, "连接失败");
    }
}
