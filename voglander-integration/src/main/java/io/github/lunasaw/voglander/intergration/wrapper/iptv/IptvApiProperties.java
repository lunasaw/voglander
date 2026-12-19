package io.github.lunasaw.voglander.intergration.wrapper.iptv;

import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.scheduling.support.CronExpression;
import org.springframework.stereotype.Component;

import java.net.URI;

@Getter
@Setter
@Component
@ConfigurationProperties("iptv.api")
public class IptvApiProperties {
    private boolean enable;
    private String baseUrl = "https://iptv-org.github.io/api";
    private int timeout = 30000;
    private int retryTimes = 3;
    private int retryDelayMs = 5000;
    private String syncCron = "0 0 2 * * ?";
    private String syncMode = "incremental";

    public void validate() {
        URI base = parseHttpUri(baseUrl);
        if (base == null || base.getQuery() != null || base.getFragment() != null || !base.normalize().equals(base)) {
            throw new IllegalArgumentException("iptv.api.base-url 无效");
        }
        if (timeout <= 0 || timeout > 60000 || retryTimes < 0 || retryTimes > 3 || retryDelayMs < 1 || retryDelayMs > 30000) {
            throw new IllegalArgumentException("IPTV 超时或重试配置无效");
        }
        if (!CronExpression.isValidExpression(syncCron)
            || !("full".equalsIgnoreCase(syncMode) || "incremental".equalsIgnoreCase(syncMode))) {
            throw new IllegalArgumentException("IPTV 同步调度配置无效");
        }
    }

    static URI parseHttpUri(String value) {
        if (value == null) {
            return null;
        }
        try {
            URI uri = URI.create(value);
            if (uri.getHost() != null && uri.getUserInfo() == null
                && ("https".equalsIgnoreCase(uri.getScheme()) || "http".equalsIgnoreCase(uri.getScheme()))) {
                return uri;
            }
        } catch (IllegalArgumentException ignored) {
            // Never propagate a URI that might contain credentials.
        }
        return null;
    }
}
