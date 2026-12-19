package io.github.lunasaw.voglander.intergration.wrapper.iptv;

public final class IptvApiParseException extends IptvApiException {
    IptvApiParseException(String field) {
        super(-3, field == null ? "响应格式错误" : "字段缺失或不合法 " + field);
    }
}
