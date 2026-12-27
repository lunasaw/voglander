package io.github.lunasaw.voglander.manager.event;

import java.time.Clock;
import java.time.Instant;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import io.github.lunasaw.voglander.client.service.event.EventResourceAuthorizer;
import io.github.lunasaw.voglander.manager.domaon.dto.RoleDTO;
import io.github.lunasaw.voglander.manager.domaon.dto.UserDTO;
import io.github.lunasaw.voglander.manager.manager.UserManager;
import io.github.lunasaw.voglander.manager.service.UserService;
import io.github.lunasaw.voglander.repository.event.EventResourceAclStore;
import io.github.lunasaw.voglander.repository.event.EventResourceAclStore.AclRuleRow;

/**
 * Unified session, active-role functional permission, and historical registration resource ACL evaluator.
 * Shared by event HTTP queries and event SSE delivery; default-deny with explicit DENY precedence.
 */
@Component
public class EventResourceAclManager implements EventResourceAuthorizer {

    public enum PrincipalType {
        USER,
        ROLE
    }

    public enum ScopeType {
        SITE,
        DEVICE,
        CHANNEL
    }

    public enum Effect {
        ALLOW,
        DENY
    }

    private final EventResourceAclStore aclStore;
    private final UserService userService;
    private final UserManager userManager;
    private final Clock clock;

    @Autowired
    private EventRegistrationIdentityManager registrations;

    @Autowired
    public EventResourceAclManager(EventResourceAclStore aclStore,
                                   UserService userService,
                                   UserManager userManager) {
        this(aclStore, userService, userManager, Clock.systemUTC());
    }

    public EventResourceAclManager(EventResourceAclStore aclStore,
                                   UserService userService,
                                   UserManager userManager,
                                   Clock clock) {
        this.aclStore = Objects.requireNonNull(aclStore, "aclStore must not be null");
        this.userService = Objects.requireNonNull(userService, "userService must not be null");
        this.userManager = Objects.requireNonNull(userManager, "userManager must not be null");
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
    }

    /**
     * Grants or updates an ACL rule for a user or role on a site, device generation, or channel generation.
     * Enforces strict scope invariants: {@code SITE} requires both registration IDs null; {@code DEVICE}
     * requires non-null {@code registrationId} and null {@code channelRegistrationId}; {@code CHANNEL}
     * requires both non-null.
     */
    @Transactional(rollbackFor = Exception.class)
    public String grant(PrincipalType principalType, long principalId, String siteId, ScopeType scopeType,
                        String registrationId, String channelRegistrationId, Effect effect) {
        validateRule(principalType, principalId, siteId, scopeType, registrationId, channelRegistrationId, effect);
        if (!servesSite(siteId)) {
            throw new IllegalStateException("SITE_MISMATCH");
        }
        AclRuleRow existing = aclStore.findByUniqueKey(
            principalType.name(), principalId, siteId, scopeType.name(), registrationId, channelRegistrationId).orElse(null);
        return grant(aclStore, clock, principalType, principalId, siteId, scopeType, registrationId,
            channelRegistrationId, effect, existing);
    }

    static void validateRule(PrincipalType principalType, long principalId, String siteId, ScopeType scopeType,
                             String registrationId, String channelRegistrationId, Effect effect) {
        Objects.requireNonNull(principalType, "principalType must not be null");
        Objects.requireNonNull(scopeType, "scopeType must not be null");
        Objects.requireNonNull(effect, "effect must not be null");
        if (principalId < 1) {
            throw new IllegalArgumentException("principalId must be >= 1");
        }
        if (!EventPlatformProperties.isValidSiteId(siteId)) {
            throw new IllegalArgumentException("Invalid siteId");
        }
        validateScope(scopeType, registrationId, channelRegistrationId);
    }

    /** Apply only to the version already inspected by the caller. Never turn a lost insert into an update. */
    static String grant(EventResourceAclStore aclStore, Clock clock, PrincipalType principalType, long principalId,
                        String siteId, ScopeType scopeType, String registrationId, String channelRegistrationId,
                        Effect effect, AclRuleRow expected) {
        validateRule(principalType, principalId, siteId, scopeType, registrationId, channelRegistrationId, effect);
        Instant now = clock.instant();
        if (expected != null) {
            if (!expected.principalType().equals(principalType.name()) || expected.principalId() != principalId
                    || !expected.siteId().equals(siteId) || !expected.scopeType().equals(scopeType.name())
                    || !Objects.equals(expected.registrationId(), registrationId)
                    || !Objects.equals(expected.channelRegistrationId(), channelRegistrationId)) {
                throw new IllegalArgumentException("ACL target mismatch");
            }
            if (!expected.effect().equals(effect.name())) {
                // Keep the version strictly monotone even on a coarse clock or a backward wall-clock step.
                Instant previous = Instant.parse(expected.updatedAt());
                String next = EventUtcTimestamps.format(now.isAfter(previous) ? now : previous.plusNanos(1));
                if (aclStore.updateEffect(expected, effect.name(), next) != 1) {
                    throw new IllegalStateException("ACL version conflict");
                }
            }
            return expected.aclId();
        }
        String aclId = EventUtcTimestamps.newId32();
        String timestamp = EventUtcTimestamps.format(now);
        AclRuleRow row = new AclRuleRow(
            aclId, principalType.name(), principalId, siteId, scopeType.name(),
            registrationId, channelRegistrationId, effect.name(), timestamp, timestamp
        );
        if (aclStore.insert(row) != 1) {
            throw new IllegalStateException("Failed to insert ACL rule");
        }
        return aclId;
    }

    @Transactional(rollbackFor = Exception.class)
    public boolean revoke(String aclId) {
        if (!EventUtcTimestamps.isValidId32(aclId)) {
            throw new IllegalArgumentException("aclId must be a 32-char lowercase hex ID");
        }
        return aclStore.findById(aclId).filter(row -> servesSite(row.siteId()))
            .map(row -> revoke(aclStore, row)).orElse(false);
    }

    static boolean revoke(EventResourceAclStore aclStore, AclRuleRow expected) {
        return aclStore.deleteIfUnchanged(expected) == 1;
    }

    @Override
    public boolean isSessionActive(SessionPrincipal principal) {
        return resolveActiveSessionUser(principal) != null;
    }

    @Override
    public boolean hasActivePermission(SessionPrincipal principal, String requiredPermission) {
        return authorizedUser(principal, requiredPermission) != null;
    }

    private UserDTO authorizedUser(SessionPrincipal principal, String requiredPermission) {
        UserDTO user = resolveActiveSessionUser(principal);
        if (user == null || requiredPermission == null || requiredPermission.isBlank()
                || !userManager.hasActiveRolePermission(principal.userId(), requiredPermission)) {
            return null;
        }
        return user;
    }

    // A frame must see one committed set of session, function, user and role rules across all batches.
    @Override
    @Transactional(readOnly = true, propagation = Propagation.REQUIRES_NEW, isolation = Isolation.REPEATABLE_READ)
    public Decision authorize(SessionPrincipal principal, String requiredPermission, ResourceTarget target) {
        UserDTO user = authorizedUser(principal, requiredPermission);
        if (user == null) {
            return Decision.DENY;
        }
        if (target == null
                || !servesSite(target.siteId())
                || !EventUtcTimestamps.isValidId32(target.registrationId())
                || (target.channelRegistrationId() != null && !EventUtcTimestamps.isValidId32(target.channelRegistrationId()))) {
            return Decision.DENY;
        }

        Set<Long> enabledRoleIds = enabledRoleIds(user);
        List<AclRuleRow> rules = aclStore.findMatchingForTarget(
            target.siteId(), principal.userId(), enabledRoleIds,
            target.registrationId(), target.channelRegistrationId());

        boolean allowed = false;
        for (AclRuleRow rule : rules) {
            if (!matchesTarget(rule, target)) {
                continue;
            }
            if (Effect.DENY.name().equals(rule.effect())) {
                return Decision.DENY;
            }
            if (Effect.ALLOW.name().equals(rule.effect())) {
                allowed = true;
            }
        }
        return allowed ? Decision.ALLOW : Decision.DENY;
    }

    // Each HTTP recheck needs a fresh view, including when called from an existing transaction.
    @Override
    @Transactional(readOnly = true, propagation = Propagation.REQUIRES_NEW, isolation = Isolation.REPEATABLE_READ)
    public AuthorizedScope resolveQueryScope(SessionPrincipal principal, String requiredPermission, String siteId) {
        UserDTO user = authorizedUser(principal, requiredPermission);
        if (user == null || !servesSite(siteId)) {
            return AuthorizedScope.denied(siteId);
        }

        Set<Long> enabledRoleIds = enabledRoleIds(user);
        List<AclRuleRow> rules = aclStore.findAllForPrincipalsInSite(siteId, principal.userId(), enabledRoleIds);

        return scopeForRules(siteId, rules);
    }

    static AuthorizedScope scopeForRules(String siteId, List<AclRuleRow> rules) {
        boolean siteAllow = false;
        Set<String> deniedRegs = new LinkedHashSet<>();
        Set<ChannelScope> deniedChannels = new LinkedHashSet<>();
        Set<String> rawAllowedRegs = new LinkedHashSet<>();
        Set<ChannelScope> rawAllowedChannels = new LinkedHashSet<>();

        for (AclRuleRow rule : rules) {
            if (!siteId.equals(rule.siteId())) {
                continue;
            }
            boolean deny = Effect.DENY.name().equals(rule.effect());
            boolean allow = Effect.ALLOW.name().equals(rule.effect());
            if (!deny && !allow) {
                continue;
            }
            if (ScopeType.SITE.name().equals(rule.scopeType())) {
                if (deny) {
                    return AuthorizedScope.denied(siteId);
                }
                siteAllow = true;
            } else if (ScopeType.DEVICE.name().equals(rule.scopeType()) && rule.registrationId() != null) {
                if (deny) {
                    deniedRegs.add(rule.registrationId());
                } else {
                    rawAllowedRegs.add(rule.registrationId());
                }
            } else if (ScopeType.CHANNEL.name().equals(rule.scopeType())
                    && rule.registrationId() != null && rule.channelRegistrationId() != null) {
                ChannelScope pair = new ChannelScope(rule.registrationId(), rule.channelRegistrationId());
                if (deny) {
                    deniedChannels.add(pair);
                } else {
                    rawAllowedChannels.add(pair);
                }
            }
        }

        if (siteAllow) {
            return new AuthorizedScope(ScopeMode.ALL_IN_SITE, siteId, Set.of(), Set.of(), deniedRegs, deniedChannels);
        }

        Set<String> allowedRegs = new LinkedHashSet<>();
        for (String regId : rawAllowedRegs) {
            if (!deniedRegs.contains(regId)) {
                allowedRegs.add(regId);
            }
        }
        Set<ChannelScope> allowedChannels = new LinkedHashSet<>();
        for (ChannelScope pair : rawAllowedChannels) {
            if (!deniedRegs.contains(pair.registrationId()) && !deniedChannels.contains(pair)) {
                allowedChannels.add(pair);
            }
        }

        if (allowedRegs.isEmpty() && allowedChannels.isEmpty()) {
            return AuthorizedScope.denied(siteId);
        }
        return new AuthorizedScope(ScopeMode.SCOPED, siteId, allowedRegs, allowedChannels, deniedRegs, deniedChannels);
    }

    private boolean servesSite(String siteId) {
        return EventPlatformProperties.isValidSiteId(siteId)
            && (registrations == null || registrations.currentSiteId().filter(siteId::equals).isPresent());
    }

    private UserDTO resolveActiveSessionUser(SessionPrincipal principal) {
        if (principal == null
                || principal.userId() < 1
                || principal.sessionId() == null
                || principal.sessionId().isBlank()
                || principal.expiresAt() == null
                || !principal.expiresAt().isAfter(clock.instant())) {
            return null;
        }
        UserDTO user = userService.getUserBySession(principal.userId(), principal.sessionId());
        if (user == null || !Objects.equals(user.getId(), principal.userId()) || !Integer.valueOf(1).equals(user.getStatus())) {
            return null;
        }
        return user;
    }

    private static Set<Long> enabledRoleIds(UserDTO user) {
        if (user.getRoles() == null || user.getRoles().isEmpty()) {
            return Set.of();
        }
        Set<Long> ids = new LinkedHashSet<>();
        for (RoleDTO role : user.getRoles()) {
            if (role != null && role.getId() != null && role.getId() >= 1 && Integer.valueOf(1).equals(role.getStatus())) {
                ids.add(role.getId());
            }
        }
        return ids;
    }

    private static boolean matchesTarget(AclRuleRow rule, ResourceTarget target) {
        if (!target.siteId().equals(rule.siteId())) {
            return false;
        }
        if (ScopeType.SITE.name().equals(rule.scopeType())) {
            return rule.registrationId() == null && rule.channelRegistrationId() == null;
        }
        if (ScopeType.DEVICE.name().equals(rule.scopeType())) {
            return rule.channelRegistrationId() == null
                && target.registrationId().equals(rule.registrationId());
        }
        if (ScopeType.CHANNEL.name().equals(rule.scopeType())) {
            return target.channelRegistrationId() != null
                && target.registrationId().equals(rule.registrationId())
                && target.channelRegistrationId().equals(rule.channelRegistrationId());
        }
        return false;
    }

    private static void validateScope(ScopeType scopeType, String registrationId, String channelRegistrationId) {
        switch (scopeType) {
            case SITE -> {
                if (registrationId != null || channelRegistrationId != null) {
                    throw new IllegalArgumentException("SITE scope requires null registrationId and channelRegistrationId");
                }
            }
            case DEVICE -> {
                if (!EventUtcTimestamps.isValidId32(registrationId) || channelRegistrationId != null) {
                    throw new IllegalArgumentException("DEVICE scope requires 32-char registrationId and null channelRegistrationId");
                }
            }
            case CHANNEL -> {
                if (!EventUtcTimestamps.isValidId32(registrationId) || !EventUtcTimestamps.isValidId32(channelRegistrationId)) {
                    throw new IllegalArgumentException("CHANNEL scope requires 32-char registrationId and channelRegistrationId");
                }
            }
        }
    }
}
