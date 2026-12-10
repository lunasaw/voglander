package io.github.lunasaw.voglander.intergration.wrapper.gb28181.cascade;

import java.util.function.LongSupplier;

import javax.sql.DataSource;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import io.github.lunasaw.voglander.intergration.wrapper.gb28181.cascade.CascadePinnedPeer.LocalMediaGeneration;
import lombok.extern.slf4j.Slf4j;

/**
 * Opt-in managed initial INVITE admission. The peer is always the pinned production peer; only the
 * media node generation is pluggable. Without a {@link LocalMediaGeneration} bean every managed
 * request is rejected before any media resource is acquired.
 *
 * <p><b>DEFAULT BEHAVIOR:</b> This configuration is disabled by default. Enable explicitly with
 * {@code voglander.cascade.managed-peer.enabled=true} and configure:
 * <ul>
 *   <li>{@code local-site}: this site's identity</li>
 *   <li>{@code peer-site}: pinned upper peer site</li>
 *   <li>{@code upper-platform-id}: GB28181 platform ID of the upper peer</li>
 * </ul>
 *
 * <p><b>PRODUCTION GAP:</b> No {@code LocalMediaGeneration} bean exists. When enabled without
 * a media generation source, all managed INVITEs are rejected with HTTP 403 and zero media
 * allocation. See {@code docs/cascade/trusted-generation-gap-analysis.md}.
 */
@Slf4j
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(name = "voglander.cascade.managed-peer.enabled", havingValue = "true")
public class CascadeManagedAdmissionConfig {

    @Bean
    public CascadeManagedAdmission cascadeManagedAdmission(DataSource dataSource,
        ObjectProvider<LocalMediaGeneration> mediaGeneration,
        @Value("${voglander.cascade.managed-peer.local-site:}") String localSite,
        @Value("${voglander.cascade.managed-peer.peer-site:}") String peerSite,
        @Value("${voglander.cascade.managed-peer.upper-platform-id:}") String upperPlatformId) {
        if (localSite.isBlank() || peerSite.isBlank() || upperPlatformId.isBlank()) {
            throw new IllegalStateException(
                "Managed peer admission requires local-site, peer-site and upper-platform-id");
        }
        var trusted = new CascadePinnedPeer(dataSource, localSite, peerSite, mediaGeneration.getIfAvailable());
        if (!trusted.attestsMedia()) {
            log.warn("PRODUCTION GAP: No media node generation is wired; every managed INVITE will be rejected. "
                + "See docs/cascade/trusted-generation-gap-analysis.md for required prerequisites.");
        }
        LongSupplier clock = System::currentTimeMillis;
        return new CascadeManagedAdmission(dataSource, localSite, peerSite, upperPlatformId, trusted, clock);
    }
}
