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

    enum ScopeMode {
        DENIED,
        ALL_IN_SITE,
        SCOPED
    }

    record AuthorizedScope(
        ScopeMode mode,
        String siteId,
        Set<String> allowedRegistrations,
        Set<String> allowedChannelRegistrations,
        Set<String> deniedRegistrations,
        Set<String> deniedChannelRegistrations
    ) {
        public AuthorizedScope {
            Objects.requireNonNull(mode, "mode must not be null");
            allowedRegistrations = allowedRegistrations == null ? Set.of() : Set.copyOf(allowedRegistrations);
            allowedChannelRegistrations = allowedChannelRegistrations == null ? Set.of() : Set.copyOf(allowedChannelRegistrations);
            deniedRegistrations = deniedRegistrations == null ? Set.of() : Set.copyOf(deniedRegistrations);
            deniedChannelRegistrations = deniedChannelRegistrations == null ? Set.of() : Set.copyOf(deniedChannelRegistrations);
        }

        public static AuthorizedScope denied(String siteId) {
            return new AuthorizedScope(ScopeMode.DENIED, siteId, Set.of(), Set.of(), Set.of(), Set.of());
        }

        /**
         * Evaluates whether this resolved query scope permits the given historical registration target.
         * Semantics match {@link EventResourceAuthorizer#authorize(SessionPrincipal, String, ResourceTarget)}.
         */
        public boolean permits(ResourceTarget target) {
            if (target == null || mode == ScopeMode.DENIED || siteId == null || !siteId.equals(target.siteId())) {
                return false;
            }
            String regId = target.registrationId();
            if (regId == null || regId.isBlank()) {
                return false;
            }
            if (deniedRegistrations.contains(regId)) {
                return false;
            }
            String chRegId = target.channelRegistrationId();
            if (chRegId != null && deniedChannelRegistrations.contains(chRegId)) {
                return false;
            }
            if (mode == ScopeMode.ALL_IN_SITE) {
                return true;
            }
            return allowedRegistrations.contains(regId)
                || (chRegId != null && allowedChannelRegistrations.contains(chRegId));
        }
    }

    Decision authorize(SessionPrincipal principal, String requiredPermission, ResourceTarget target);

    boolean isSessionActive(SessionPrincipal principal);

    AuthorizedScope resolveQueryScope(SessionPrincipal principal, String requiredPermission, String siteId);
}
