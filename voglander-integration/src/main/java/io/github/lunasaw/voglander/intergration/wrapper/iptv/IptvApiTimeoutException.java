package io.github.lunasaw.voglander.intergration.wrapper.iptv;

public final class IptvApiTimeoutException extends IptvApiException {
    IptvApiTimeoutException() {
        super(-1, "请求超时");
    }
}
