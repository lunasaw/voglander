package io.github.lunasaw.voglander.manager.event;

import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Predicate;
import java.util.regex.Pattern;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

import lombok.extern.slf4j.Slf4j;

/**
 * Platform-level configuration for Device Perception Events V1.0 prerequisites.
 * {@code voglander.site-id} is strictly validated and NEVER falls back to {@code gateway.node-id}.
 */
@Slf4j
@Component
@ConfigurationProperties(prefix = "voglander")
public class EventPlatformProperties {

    private static final Pattern SITE_ID_PATTERN = Pattern.compile("^[A-Za-z0-9][A-Za-z0-9_.:-]{0,127}$");

    private final AtomicReference<String> reported = new AtomicReference<>();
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

    /** Diagnostic changes only. A missing or conflicting site must not disable unrelated device operations. */
    Optional<String> deploymentSite(Predicate<String> acceptsExistingData) {
        Optional<String> configured = validatedSiteId();
        Optional<String> effective = configured.filter(acceptsExistingData);
        if (effective.isPresent()) {
            reported.set(null);
        } else {
            String reason = configured.isEmpty() ? "SITE_UNSET_OR_INVALID" : "SITE_CONFLICT";
            if (!reason.equals(reported.getAndSet(reason))) {
                log.warn("Event registration unavailable, reason={}", reason);
            }
        }
        return effective;
    }
}
