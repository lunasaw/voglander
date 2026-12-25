package io.github.lunasaw.voglander.manager.event;

import java.util.Optional;
import java.util.regex.Pattern;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * Platform-level configuration for Device Perception Events V1.0 prerequisites.
 * {@code voglander.site-id} is strictly validated and NEVER falls back to {@code gateway.node-id}.
 */
@Component
@ConfigurationProperties(prefix = "voglander")
public class EventPlatformProperties {

    private static final Pattern SITE_ID_PATTERN = Pattern.compile("^[A-Za-z0-9][A-Za-z0-9_.:-]{0,127}$");

    private String siteId;

    public EventPlatformProperties() {}

    public EventPlatformProperties(String siteId) {
        this.siteId = siteId;
    }

    public String getSiteId() {
        return siteId;
    }

    public void setSiteId(String siteId) {
        this.siteId = siteId;
    }

    public static boolean isValidSiteId(String candidate) {
        return candidate != null && SITE_ID_PATTERN.matcher(candidate).matches();
    }

    public Optional<String> validatedSiteId() {
        return isValidSiteId(siteId) ? Optional.of(siteId) : Optional.empty();
    }
}
