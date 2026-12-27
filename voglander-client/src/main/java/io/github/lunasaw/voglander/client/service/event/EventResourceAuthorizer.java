package io.github.lunasaw.voglander.client.service.event;

import java.time.Instant;
import java.util.Objects;
import java.util.Set;

/**
 * Unified session, functional permission, and historical registration resource ACL authorizer
 * shared by event HTTP queries and event SSE delivery.
 */
public interface EventResourceAuthorizer {

    enum Decision {
        ALLOW,
        DENY
    }

    record SessionPrincipal(long userId, String sessionId, Instant expiresAt) {}

    record ResourceTarget(String siteId, String registrationId, String channelRegistrationId) {}

    /**
     * Exact paired device+channel registration key for channel-scoped ACL rules.
     */
    record ChannelScope(String registrationId, String channelRegistrationId) {
        public ChannelScope {
            if (registrationId == null || registrationId.isBlank()) {
                throw new IllegalArgumentException("registrationId must not be blank");
            }
            if (channelRegistrationId == null || channelRegistrationId.isBlank()) {
                throw new IllegalArgumentException("channelRegistrationId must not be blank");
            }
        }
    }

    enum ScopeMode {
        DENIED,
        ALL_IN_SITE,
        SCOPED
    }

    record AuthorizedScope(
        ScopeMode mode,
        String siteId,
        Set<String> allowedRegistrations,
        Set<ChannelScope> allowedChannels,
        Set<String> deniedRegistrations,
        Set<ChannelScope> deniedChannels
    ) {
        public AuthorizedScope {
            Objects.requireNonNull(mode, "mode must not be null");
            allowedRegistrations = allowedRegistrations == null ? Set.of() : Set.copyOf(allowedRegistrations);
            allowedChannels = allowedChannels == null ? Set.of() : Set.copyOf(allowedChannels);
            deniedRegistrations = deniedRegistrations == null ? Set.of() : Set.copyOf(deniedRegistrations);
            deniedChannels = deniedChannels == null ? Set.of() : Set.copyOf(deniedChannels);
        }

        public static AuthorizedScope denied(String siteId) {
            return new AuthorizedScope(ScopeMode.DENIED, siteId, Set.of(), Set.of(), Set.of(), Set.of());
        }

        /**
         * Evaluates whether this resolved query scope permits the given historical registration target.
         * Enforces identical identifier validation and paired-channel matching as
         * {@link EventResourceAuthorizer#authorize(SessionPrincipal, String, ResourceTarget)}.
         */
        public boolean permits(ResourceTarget target) {
            if (target == null || mode == ScopeMode.DENIED || siteId == null || !siteId.equals(target.siteId())) {
                return false;
            }
            String regId = target.registrationId();
            if (!isLowerHex32(regId)) {
                return false;
            }
            String chRegId = target.channelRegistrationId();
            if (chRegId != null && !isLowerHex32(chRegId)) {
                return false;
            }
            if (deniedRegistrations.contains(regId)) {
                return false;
            }
            ChannelScope channelScope = chRegId == null ? null : new ChannelScope(regId, chRegId);
            if (channelScope != null && deniedChannels.contains(channelScope)) {
                return false;
            }
            if (mode == ScopeMode.ALL_IN_SITE) {
                return true;
            }
            return allowedRegistrations.contains(regId)
                || (channelScope != null && allowedChannels.contains(channelScope));
        }

        private static boolean isLowerHex32(String value) {
            if (value == null || value.length() != 32) {
                return false;
            }
            for (int i = 0; i < 32; i++) {
                char c = value.charAt(i);
                if (!((c >= '0' && c <= '9') || (c >= 'a' && c <= 'f'))) {
                    return false;
                }
            }
            return true;
        }
    }

    Decision authorize(SessionPrincipal principal, String requiredPermission, ResourceTarget target);

    boolean isSessionActive(SessionPrincipal principal);

    /** Distinguish functional denial from an empty resource scope without checking whether an event exists. */
    default boolean hasActivePermission(SessionPrincipal principal, String requiredPermission) {
        return false;
    }

    AuthorizedScope resolveQueryScope(SessionPrincipal principal, String requiredPermission, String siteId);
}
