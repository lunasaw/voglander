package io.github.lunasaw.voglander.intergration.wrapper.iptv;

import lombok.Getter;

/** Only safe messages may cross the integration boundary. Never keep a raw transport exception as cause. */
@Getter
public class IptvApiException extends RuntimeException {
    private final int code;

    IptvApiException(int code, String message) {
        super(message);
        this.code = code;
    }
}
