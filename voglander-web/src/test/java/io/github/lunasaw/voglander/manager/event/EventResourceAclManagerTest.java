package io.github.lunasaw.voglander.manager.event;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.util.ReflectionTestUtils;

import io.github.lunasaw.voglander.client.service.event.EventResourceAuthorizer.AuthorizedScope;
import io.github.lunasaw.voglander.client.service.event.EventResourceAuthorizer.Decision;
import io.github.lunasaw.voglander.client.service.event.EventResourceAuthorizer.ResourceTarget;
import io.github.lunasaw.voglander.client.service.event.EventResourceAuthorizer.ScopeMode;
import io.github.lunasaw.voglander.client.service.event.EventResourceAuthorizer.SessionPrincipal;
import io.github.lunasaw.voglander.manager.domaon.dto.RoleDTO;
import io.github.lunasaw.voglander.manager.domaon.dto.UserDTO;
import io.github.lunasaw.voglander.manager.event.EventResourceAclManager.Effect;
import io.github.lunasaw.voglander.manager.event.EventResourceAclManager.PrincipalType;
import io.github.lunasaw.voglander.manager.event.EventResourceAclManager.ScopeType;
import io.github.lunasaw.voglander.manager.manager.UserManager;
import io.github.lunasaw.voglander.manager.service.UserService;
import io.github.lunasaw.voglander.repository.config.SqliteSchemaInitializer;
import io.github.lunasaw.voglander.repository.event.EventResourceAclStore;

@DisplayName("PR-1 — EventResourceAclManager 历史登记资源 ACL 与统一授权契约测试")
class EventResourceAclManagerTest {

    private static final String SITE_A = "site-a";
    private static final String SITE_B = "site-b";
    private static final String PERM_QUERY = "Device:Device:Query";
    private static final String REG_OLD = "11111111111111111111111111111111";
    private static final String REG_NEW = "22222222222222222222222222222222";
    private static final String REG_OTHER = "33333333333333333333333333333333";
    private static final String CH_1 = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa";
    private static final String CH_2 = "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb";
    private static final String CH_NEW = "cccccccccccccccccccccccccccccccc";
    private static final Instant NOW = Instant.parse("2026-12-25T10:00:00Z");

    @TempDir
    Path tempDir;

    private UserService userService;
    private UserManager userManager;
    private EventResourceAclManager aclManager;

    @BeforeEach
    void setUp() {
        DriverManagerDataSource dataSource = new DriverManagerDataSource();
        dataSource.setDriverClassName("org.sqlite.JDBC");
        dataSource.setUrl("jdbc:sqlite:" + tempDir.resolve("event-acl-test.db").toAbsolutePath() + "?busy_timeout=10000");

        SqliteSchemaInitializer initializer = new SqliteSchemaInitializer();
        ReflectionTestUtils.setField(initializer, "dataSource", dataSource);
        initializer.initSchemaIfEmpty();

        EventResourceAclStore store = new EventResourceAclStore(new JdbcTemplate(dataSource));
        userService = mock(UserService.class);
        userManager = mock(UserManager.class);
        aclManager = new EventResourceAclManager(store, userService, userManager, Clock.fixed(NOW, ZoneOffset.UTC));
    }

    private UserDTO activeUser(long userId, RoleDTO... roles) {
        UserDTO user = new UserDTO();
        user.setId(userId);
        user.setStatus(1);
        user.setRoles(List.of(roles));
        return user;
    }

    private RoleDTO role(long roleId, int status) {
        RoleDTO role = new RoleDTO();
        role.setId(roleId);
        role.setStatus(status);
        return role;
    }

    private SessionPrincipal activePrincipal(long userId, String sid) {
        return new SessionPrincipal(userId, sid, NOW.plusSeconds(300));
    }

    @Test
    void sessionValidationRejectsNullExpiredRevokedAndDisabledUsers() {
        UserDTO enabled = activeUser(10L, role(1L, 1));
        when(userService.getUserBySession(10L, "sid-ok")).thenReturn(enabled);
        when(userService.getUserBySession(10L, "sid-revoked")).thenReturn(null);

        UserDTO disabled = activeUser(11L, role(1L, 1));
        disabled.setStatus(0);
        when(userService.getUserBySession(11L, "sid-disabled")).thenReturn(disabled);

        assertFalse(aclManager.isSessionActive(null));
        assertFalse(aclManager.isSessionActive(new SessionPrincipal(0L, "sid-ok", NOW.plusSeconds(10))));
        assertFalse(aclManager.isSessionActive(new SessionPrincipal(10L, "  ", NOW.plusSeconds(10))));
        assertFalse(aclManager.isSessionActive(new SessionPrincipal(10L, "sid-ok", null)));
        assertFalse(aclManager.isSessionActive(new SessionPrincipal(10L, "sid-ok", NOW)));
        assertFalse(aclManager.isSessionActive(new SessionPrincipal(10L, "sid-ok", NOW.minusSeconds(1))));
        assertFalse(aclManager.isSessionActive(activePrincipal(10L, "sid-revoked")));
        assertFalse(aclManager.isSessionActive(activePrincipal(11L, "sid-disabled")));
        assertTrue(aclManager.isSessionActive(activePrincipal(10L, "sid-ok")));
    }

    @Test
    void deniesWhenMissingFunctionalPermissionOrDisabledRoleOnly() {
        when(userService.getUserBySession(20L, "sid-20")).thenReturn(activeUser(20L, role(100L, 0), role(101L, 1)));
        when(userManager.hasActiveRolePermission(20L, PERM_QUERY)).thenReturn(false);

        aclManager.grant(PrincipalType.USER, 20L, SITE_A, ScopeType.SITE, null, null, Effect.ALLOW);
        SessionPrincipal principal = activePrincipal(20L, "sid-20");
        ResourceTarget target = new ResourceTarget(SITE_A, REG_OLD, null);

        // Missing functional permission -> DENY even with SITE ALLOW.
        assertEquals(Decision.DENY, aclManager.authorize(principal, PERM_QUERY, target));
        assertEquals(ScopeMode.DENIED, aclManager.resolveQueryScope(principal, PERM_QUERY, SITE_A).mode());

        // Grant functional permission, revoke USER SITE ALLOW, grant only disabled role 100 -> still DENY.
        when(userManager.hasActiveRolePermission(20L, PERM_QUERY)).thenReturn(true);
        String userAcl = aclManager.grant(PrincipalType.USER, 20L, SITE_A, ScopeType.SITE, null, null, Effect.ALLOW);
        assertTrue(aclManager.revoke(userAcl));
        aclManager.grant(PrincipalType.ROLE, 100L, SITE_A, ScopeType.SITE, null, null, Effect.ALLOW);

        assertEquals(Decision.DENY, aclManager.authorize(principal, PERM_QUERY, target));
        assertEquals(ScopeMode.DENIED, aclManager.resolveQueryScope(principal, PERM_QUERY, SITE_A).mode());

        // Granting enabled role 101 -> ALLOW!
        aclManager.grant(PrincipalType.ROLE, 101L, SITE_A, ScopeType.DEVICE, REG_OLD, null, Effect.ALLOW);
        assertEquals(Decision.ALLOW, aclManager.authorize(principal, PERM_QUERY, target));
    }

    @Test
    void enforcesE13PartialChannelPermissionAndE27GenerationalIsolation() {
        when(userService.getUserBySession(30L, "sid-30")).thenReturn(activeUser(30L, role(200L, 1)));
        when(userManager.hasActiveRolePermission(30L, PERM_QUERY)).thenReturn(true);
        SessionPrincipal principal = activePrincipal(30L, "sid-30");

        // E13: CHANNEL ALLOW on (REG_OLD, CH_1) ONLY.
        aclManager.grant(PrincipalType.USER, 30L, SITE_A, ScopeType.CHANNEL, REG_OLD, CH_1, Effect.ALLOW);

        // Device-level event (channelRegistrationId == null) MUST be DENIED!
        assertEquals(Decision.DENY, aclManager.authorize(principal, PERM_QUERY, new ResourceTarget(SITE_A, REG_OLD, null)));
        // Granted channel ALLOWED; other channel DENIED; new generation DENIED (E27).
        assertEquals(Decision.ALLOW, aclManager.authorize(principal, PERM_QUERY, new ResourceTarget(SITE_A, REG_OLD, CH_1)));
        assertEquals(Decision.DENY, aclManager.authorize(principal, PERM_QUERY, new ResourceTarget(SITE_A, REG_OLD, CH_2)));
        assertEquals(Decision.DENY, aclManager.authorize(principal, PERM_QUERY, new ResourceTarget(SITE_A, REG_NEW, CH_NEW)));
        assertEquals(Decision.DENY, aclManager.authorize(principal, PERM_QUERY, new ResourceTarget(SITE_B, REG_OLD, CH_1)));

        AuthorizedScope scope = aclManager.resolveQueryScope(principal, PERM_QUERY, SITE_A);
        assertEquals(ScopeMode.SCOPED, scope.mode());
        assertTrue(scope.allowedRegistrations().isEmpty());
        assertEquals(java.util.Set.of(CH_1), scope.allowedChannelRegistrations());
        assertFalse(scope.permits(new ResourceTarget(SITE_A, REG_OLD, null)));
        assertTrue(scope.permits(new ResourceTarget(SITE_A, REG_OLD, CH_1)));
        assertFalse(scope.permits(new ResourceTarget(SITE_A, REG_OLD, CH_2)));
    }

    @Test
    void denyAlwaysOverridesAllowAndAuthorizeMatchesResolveQueryScopeAcrossAllCombinations() {
        when(userService.getUserBySession(40L, "sid-40")).thenReturn(activeUser(40L, role(300L, 1), role(301L, 0)));
        when(userManager.hasActiveRolePermission(40L, PERM_QUERY)).thenReturn(true);
        SessionPrincipal principal = activePrincipal(40L, "sid-40");

        List<ResourceTarget> targets = List.of(
            new ResourceTarget(SITE_A, REG_OLD, null),
            new ResourceTarget(SITE_A, REG_OLD, CH_1),
            new ResourceTarget(SITE_A, REG_OLD, CH_2),
            new ResourceTarget(SITE_A, REG_NEW, null),
            new ResourceTarget(SITE_A, REG_NEW, CH_NEW),
            new ResourceTarget(SITE_A, REG_OTHER, null),
            new ResourceTarget(SITE_B, REG_OLD, null)
        );

        // Case 1: DEVICE ALLOW on REG_OLD + CHANNEL DENY on (REG_OLD, CH_1) + DEVICE DENY on REG_NEW + CHANNEL ALLOW on (REG_NEW, CH_NEW)
        String a1 = aclManager.grant(PrincipalType.ROLE, 300L, SITE_A, ScopeType.DEVICE, REG_OLD, null, Effect.ALLOW);
        String a2 = aclManager.grant(PrincipalType.USER, 40L, SITE_A, ScopeType.CHANNEL, REG_OLD, CH_1, Effect.DENY);
        String a3 = aclManager.grant(PrincipalType.ROLE, 300L, SITE_A, ScopeType.DEVICE, REG_NEW, null, Effect.DENY);
        String a4 = aclManager.grant(PrincipalType.USER, 40L, SITE_A, ScopeType.CHANNEL, REG_NEW, CH_NEW, Effect.ALLOW);
        // Disabled role SITE ALLOW must have zero effect.
        aclManager.grant(PrincipalType.ROLE, 301L, SITE_A, ScopeType.SITE, null, null, Effect.ALLOW);

        assertEquals(Decision.ALLOW, aclManager.authorize(principal, PERM_QUERY, new ResourceTarget(SITE_A, REG_OLD, null)));
        assertEquals(Decision.DENY, aclManager.authorize(principal, PERM_QUERY, new ResourceTarget(SITE_A, REG_OLD, CH_1)));
        assertEquals(Decision.ALLOW, aclManager.authorize(principal, PERM_QUERY, new ResourceTarget(SITE_A, REG_OLD, CH_2)));
        assertEquals(Decision.DENY, aclManager.authorize(principal, PERM_QUERY, new ResourceTarget(SITE_A, REG_NEW, null)));
        // DEVICE DENY on REG_NEW overrides CHANNEL ALLOW on (REG_NEW, CH_NEW)!
        assertEquals(Decision.DENY, aclManager.authorize(principal, PERM_QUERY, new ResourceTarget(SITE_A, REG_NEW, CH_NEW)));
        assertEquals(Decision.DENY, aclManager.authorize(principal, PERM_QUERY, new ResourceTarget(SITE_A, REG_OTHER, null)));
        assertEquivalence(principal, targets);

        // Case 2: Add SITE ALLOW on SITE_A -> ALL_IN_SITE with deniedRegistrations={REG_NEW} and deniedChannelRegistrations={CH_1}.
        String siteAllowId = aclManager.grant(PrincipalType.ROLE, 300L, SITE_A, ScopeType.SITE, null, null, Effect.ALLOW);
        AuthorizedScope siteScope = aclManager.resolveQueryScope(principal, PERM_QUERY, SITE_A);
        assertEquals(ScopeMode.ALL_IN_SITE, siteScope.mode());
        assertEquals(Decision.ALLOW, aclManager.authorize(principal, PERM_QUERY, new ResourceTarget(SITE_A, REG_OTHER, null)));
        assertEquals(Decision.DENY, aclManager.authorize(principal, PERM_QUERY, new ResourceTarget(SITE_A, REG_NEW, CH_NEW)));
        assertEquals(Decision.DENY, aclManager.authorize(principal, PERM_QUERY, new ResourceTarget(SITE_A, REG_OLD, CH_1)));
        assertEquivalence(principal, targets);

        // Case 3: Add SITE DENY on USER -> overrides SITE ALLOW, everything DENIED.
        String siteDenyId = aclManager.grant(PrincipalType.USER, 40L, SITE_A, ScopeType.SITE, null, null, Effect.DENY);
        assertEquals(ScopeMode.DENIED, aclManager.resolveQueryScope(principal, PERM_QUERY, SITE_A).mode());
        assertEquivalence(principal, targets);

        // Case 4: Upsert SITE DENY -> ALLOW on same unique key flips effect cleanly.
        String updatedId = aclManager.grant(PrincipalType.USER, 40L, SITE_A, ScopeType.SITE, null, null, Effect.ALLOW);
        assertEquals(siteDenyId, updatedId);
        assertEquals(ScopeMode.ALL_IN_SITE, aclManager.resolveQueryScope(principal, PERM_QUERY, SITE_A).mode());
        assertEquivalence(principal, targets);

        // Clean revoke verification.
        assertTrue(aclManager.revoke(siteAllowId));
        assertTrue(aclManager.revoke(siteDenyId));
        assertTrue(aclManager.revoke(a1));
        assertTrue(aclManager.revoke(a2));
        assertTrue(aclManager.revoke(a3));
        assertTrue(aclManager.revoke(a4));
        assertFalse(aclManager.revoke(a1));
        assertEquals(ScopeMode.DENIED, aclManager.resolveQueryScope(principal, PERM_QUERY, SITE_A).mode());
    }

    @Test
    void grantRejectsInvalidScopeCombinationsAndInvalidIds() {
        assertThrows(IllegalArgumentException.class,
            () -> aclManager.grant(PrincipalType.USER, 0L, SITE_A, ScopeType.SITE, null, null, Effect.ALLOW));
        assertThrows(IllegalArgumentException.class,
            () -> aclManager.grant(PrincipalType.USER, 1L, " bad site ", ScopeType.SITE, null, null, Effect.ALLOW));
        assertThrows(IllegalArgumentException.class,
            () -> aclManager.grant(PrincipalType.USER, 1L, SITE_A, ScopeType.SITE, REG_OLD, null, Effect.ALLOW));
        assertThrows(IllegalArgumentException.class,
            () -> aclManager.grant(PrincipalType.USER, 1L, SITE_A, ScopeType.DEVICE, null, null, Effect.ALLOW));
        assertThrows(IllegalArgumentException.class,
            () -> aclManager.grant(PrincipalType.USER, 1L, SITE_A, ScopeType.DEVICE, REG_OLD, CH_1, Effect.ALLOW));
        assertThrows(IllegalArgumentException.class,
            () -> aclManager.grant(PrincipalType.USER, 1L, SITE_A, ScopeType.CHANNEL, REG_OLD, null, Effect.ALLOW));
        assertThrows(IllegalArgumentException.class,
            () -> aclManager.grant(PrincipalType.USER, 1L, SITE_A, ScopeType.CHANNEL, null, CH_1, Effect.ALLOW));
        assertThrows(IllegalArgumentException.class,
            () -> aclManager.grant(PrincipalType.USER, 1L, SITE_A, ScopeType.DEVICE, "not-32-hex", null, Effect.ALLOW));
        assertThrows(IllegalArgumentException.class, () -> aclManager.revoke("short"));
    }

    private void assertEquivalence(SessionPrincipal principal, List<ResourceTarget> targets) {
        for (ResourceTarget target : targets) {
            Decision decision = aclManager.authorize(principal, PERM_QUERY, target);
            AuthorizedScope scope = aclManager.resolveQueryScope(principal, PERM_QUERY, target.siteId());
            assertEquals(decision == Decision.ALLOW, scope.permits(target),
                "authorize() and resolveQueryScope().permits() must match for " + target);
        }
    }
}
