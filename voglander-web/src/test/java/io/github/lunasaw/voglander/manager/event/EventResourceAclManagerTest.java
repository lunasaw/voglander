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
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.util.ReflectionTestUtils;

import io.github.lunasaw.voglander.client.service.event.EventResourceAuthorizer.AuthorizedScope;
import io.github.lunasaw.voglander.client.service.event.EventResourceAuthorizer.ChannelScope;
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
import io.github.lunasaw.voglander.repository.event.EventRegistrationIdentityStore;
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

    private JdbcTemplate jdbc;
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

        jdbc = new JdbcTemplate(dataSource);
        EventResourceAclStore store = new EventResourceAclStore(jdbc);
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
        assertFalse(aclManager.hasActivePermission(principal, PERM_QUERY));
        assertEquals(Decision.DENY, aclManager.authorize(principal, PERM_QUERY, target));
        assertEquals(ScopeMode.DENIED, aclManager.resolveQueryScope(principal, PERM_QUERY, SITE_A).mode());

        // Grant functional permission, revoke USER SITE ALLOW, grant only disabled role 100 -> still DENY.
        when(userManager.hasActiveRolePermission(20L, PERM_QUERY)).thenReturn(true);
        String userAcl = aclManager.grant(PrincipalType.USER, 20L, SITE_A, ScopeType.SITE, null, null, Effect.ALLOW);
        assertTrue(aclManager.revoke(userAcl));
        aclManager.grant(PrincipalType.ROLE, 100L, SITE_A, ScopeType.SITE, null, null, Effect.ALLOW);

        assertEquals(Decision.DENY, aclManager.authorize(principal, PERM_QUERY, target));
        assertEquals(ScopeMode.DENIED, aclManager.resolveQueryScope(principal, PERM_QUERY, SITE_A).mode());

        // Detail readback needs to distinguish missing resources from missing functional permission.
        assertTrue(aclManager.hasActivePermission(principal, PERM_QUERY));
        assertFalse(aclManager.hasActivePermission(principal, " "));
        assertFalse(aclManager.hasActivePermission(activePrincipal(20L, "sid-revoked"), PERM_QUERY));

        // Granting enabled role 101 -> ALLOW!
        aclManager.grant(PrincipalType.ROLE, 101L, SITE_A, ScopeType.DEVICE, REG_OLD, null, Effect.ALLOW);
        assertEquals(Decision.ALLOW, aclManager.authorize(principal, PERM_QUERY, target));
        when(userManager.hasActiveRolePermission(20L, PERM_QUERY)).thenReturn(false);
        assertFalse(aclManager.hasActivePermission(principal, PERM_QUERY));
    }

    @Test
    void aChangedDeploymentSiteCannotReadOrReassignAnExistingAcl() {
        var properties = new EventPlatformProperties(SITE_A);
        var authority = new EventRegistrationIdentityManager(new EventRegistrationIdentityStore(jdbc), properties);
        ReflectionTestUtils.setField(aclManager, "registrations", authority);
        when(userService.getUserBySession(20L, "sid-20")).thenReturn(activeUser(20L, role(101L, 1)));
        when(userManager.hasActiveRolePermission(20L, PERM_QUERY)).thenReturn(true);
        SessionPrincipal principal = activePrincipal(20L, "sid-20");
        String id = aclManager.grant(PrincipalType.USER, 20L, SITE_A, ScopeType.SITE, null, null, Effect.ALLOW);
        ResourceTarget target = new ResourceTarget(SITE_A, REG_OLD, null);
        assertEquals(Decision.ALLOW, aclManager.authorize(principal, PERM_QUERY, target));
        properties.setSiteId(SITE_B);
        assertEquals(Decision.DENY, aclManager.authorize(principal, PERM_QUERY, target));
        assertEquals(ScopeMode.DENIED, aclManager.resolveQueryScope(principal, PERM_QUERY, SITE_B).mode());
        assertFalse(aclManager.revoke(id));
        assertThrows(IllegalStateException.class,
            () -> aclManager.grant(PrincipalType.USER, 20L, SITE_B, ScopeType.SITE, null, null, Effect.ALLOW));
        properties.setSiteId(SITE_A);
        assertTrue(aclManager.revoke(id));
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
        // Granted channel ALLOWED; other channel DENIED; new generation & mismatched pair DENIED (E27).
        assertEquals(Decision.ALLOW, aclManager.authorize(principal, PERM_QUERY, new ResourceTarget(SITE_A, REG_OLD, CH_1)));
        assertEquals(Decision.DENY, aclManager.authorize(principal, PERM_QUERY, new ResourceTarget(SITE_A, REG_OLD, CH_2)));
        assertEquals(Decision.DENY, aclManager.authorize(principal, PERM_QUERY, new ResourceTarget(SITE_A, REG_NEW, CH_1)));
        assertEquals(Decision.DENY, aclManager.authorize(principal, PERM_QUERY, new ResourceTarget(SITE_A, REG_NEW, CH_NEW)));
        assertEquals(Decision.DENY, aclManager.authorize(principal, PERM_QUERY, new ResourceTarget(SITE_B, REG_OLD, CH_1)));

        AuthorizedScope scope = aclManager.resolveQueryScope(principal, PERM_QUERY, SITE_A);
        assertEquals(ScopeMode.SCOPED, scope.mode());
        assertTrue(scope.allowedRegistrations().isEmpty());
        assertEquals(Set.of(new ChannelScope(REG_OLD, CH_1)), scope.allowedChannels());
        assertFalse(scope.permits(new ResourceTarget(SITE_A, REG_OLD, null)));
        assertTrue(scope.permits(new ResourceTarget(SITE_A, REG_OLD, CH_1)));
        assertFalse(scope.permits(new ResourceTarget(SITE_A, REG_OLD, CH_2)));
        assertFalse(scope.permits(new ResourceTarget(SITE_A, REG_NEW, CH_1)));
    }

    @Test
    void userOnlyAclWorksWithEmptyOrNullRolesAndChunksOver100Roles() {
        // Empty role list and null role list must never produce invalid SQL IN () clauses.
        UserDTO emptyRolesUser = activeUser(50L);
        UserDTO nullRolesUser = new UserDTO();
        nullRolesUser.setId(51L);
        nullRolesUser.setStatus(1);
        nullRolesUser.setRoles(null);

        when(userService.getUserBySession(50L, "sid-50")).thenReturn(emptyRolesUser);
        when(userService.getUserBySession(51L, "sid-51")).thenReturn(nullRolesUser);
        when(userManager.hasActiveRolePermission(50L, PERM_QUERY)).thenReturn(true);
        when(userManager.hasActiveRolePermission(51L, PERM_QUERY)).thenReturn(true);

        aclManager.grant(PrincipalType.USER, 50L, SITE_A, ScopeType.DEVICE, REG_OLD, null, Effect.ALLOW);
        aclManager.grant(PrincipalType.USER, 51L, SITE_A, ScopeType.CHANNEL, REG_OLD, CH_1, Effect.ALLOW);

        SessionPrincipal p50 = activePrincipal(50L, "sid-50");
        SessionPrincipal p51 = activePrincipal(51L, "sid-51");
        assertEquals(Decision.ALLOW, aclManager.authorize(p50, PERM_QUERY, new ResourceTarget(SITE_A, REG_OLD, null)));
        assertEquals(ScopeMode.SCOPED, aclManager.resolveQueryScope(p50, PERM_QUERY, SITE_A).mode());
        assertEquals(Decision.ALLOW, aclManager.authorize(p51, PERM_QUERY, new ResourceTarget(SITE_A, REG_OLD, CH_1)));
        assertEquals(Decision.DENY, aclManager.authorize(p51, PERM_QUERY, new ResourceTarget(SITE_A, REG_OLD, null)));
        assertEquals(ScopeMode.SCOPED, aclManager.resolveQueryScope(p51, PERM_QUERY, SITE_A).mode());

        // > 100 enabled roles (125 roles): grant on role 1121 (second batch) must be honored by both paths.
        List<RoleDTO> manyRoles = new ArrayList<>();
        for (int i = 0; i < 125; i++) {
            manyRoles.add(role(1001L + i, 1));
        }
        UserDTO manyRolesUser = new UserDTO();
        manyRolesUser.setId(52L);
        manyRolesUser.setStatus(1);
        manyRolesUser.setRoles(manyRoles);
        when(userService.getUserBySession(52L, "sid-52")).thenReturn(manyRolesUser);
        when(userManager.hasActiveRolePermission(52L, PERM_QUERY)).thenReturn(true);

        aclManager.grant(PrincipalType.ROLE, 1121L, SITE_A, ScopeType.DEVICE, REG_NEW, null, Effect.ALLOW);
        SessionPrincipal p52 = activePrincipal(52L, "sid-52");
        assertEquals(Decision.ALLOW, aclManager.authorize(p52, PERM_QUERY, new ResourceTarget(SITE_A, REG_NEW, null)));
        AuthorizedScope chunkedScope = aclManager.resolveQueryScope(p52, PERM_QUERY, SITE_A);
        assertEquals(ScopeMode.SCOPED, chunkedScope.mode());
        assertEquals(Set.of(REG_NEW), chunkedScope.allowedRegistrations());
        assertTrue(chunkedScope.permits(new ResourceTarget(SITE_A, REG_NEW, CH_NEW)));
        assertFalse(chunkedScope.permits(new ResourceTarget(SITE_A, REG_OLD, null)));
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
            new ResourceTarget(SITE_A, REG_NEW, CH_1),
            new ResourceTarget(SITE_A, REG_NEW, CH_NEW),
            new ResourceTarget(SITE_A, REG_OTHER, null),
            new ResourceTarget(SITE_A, REG_OTHER, CH_1),
            new ResourceTarget(SITE_B, REG_OLD, null),
            new ResourceTarget(SITE_A, "", null),
            new ResourceTarget(SITE_A, "   ", null),
            new ResourceTarget(SITE_A, "not-32-hex", null),
            new ResourceTarget(SITE_A, "A".repeat(32), null),
            new ResourceTarget(SITE_A, REG_OLD, ""),
            new ResourceTarget(SITE_A, REG_OLD, "bad-channel-id")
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

        // Case 2: Add SITE ALLOW on SITE_A -> ALL_IN_SITE with deniedRegistrations={REG_NEW} and deniedChannels={(REG_OLD, CH_1)}.
        String siteAllowId = aclManager.grant(PrincipalType.ROLE, 300L, SITE_A, ScopeType.SITE, null, null, Effect.ALLOW);
        AuthorizedScope siteScope = aclManager.resolveQueryScope(principal, PERM_QUERY, SITE_A);
        assertEquals(ScopeMode.ALL_IN_SITE, siteScope.mode());
        assertEquals(Set.of(new ChannelScope(REG_OLD, CH_1)), siteScope.deniedChannels());
        assertEquals(Decision.ALLOW, aclManager.authorize(principal, PERM_QUERY, new ResourceTarget(SITE_A, REG_OTHER, null)));
        assertEquals(Decision.ALLOW, aclManager.authorize(principal, PERM_QUERY, new ResourceTarget(SITE_A, REG_OTHER, CH_1)));
        assertEquals(Decision.DENY, aclManager.authorize(principal, PERM_QUERY, new ResourceTarget(SITE_A, REG_NEW, CH_NEW)));
        assertEquals(Decision.DENY, aclManager.authorize(principal, PERM_QUERY, new ResourceTarget(SITE_A, REG_OLD, CH_1)));
        // Invalid/non-32-hex IDs must be rejected by BOTH authorize() and ALL_IN_SITE permits().
        assertFalse(siteScope.permits(new ResourceTarget(SITE_A, "not-32-hex", null)));
        assertFalse(siteScope.permits(new ResourceTarget(SITE_A, REG_OLD, "bad-channel-id")));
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

    @Test
    void sqliteAclConstraintsEnforceScopeAndUniqueNullRefs() {
        String ts = "2026-12-25T10:00:00.000000000Z";
        // Valid SITE rule with NULL registration_id and channel_registration_id.
        jdbc.update("""
            INSERT INTO tb_event_resource_acl (
                acl_id, principal_type, principal_id, site_id, scope_type,
                registration_id, channel_registration_id, effect, created_at, updated_at
            ) VALUES (?, 'USER', 77, ?, 'SITE', NULL, NULL, 'ALLOW', ?, ?)
            """, "1".repeat(32), SITE_A, ts, ts);

        // Duplicate SITE rule (with NULL reg IDs) violates uq_era_rule via generated registration_ref/channel_registration_ref.
        assertThrows(DataAccessException.class, () -> jdbc.update("""
            INSERT INTO tb_event_resource_acl (
                acl_id, principal_type, principal_id, site_id, scope_type,
                registration_id, channel_registration_id, effect, created_at, updated_at
            ) VALUES (?, 'USER', 77, ?, 'SITE', NULL, NULL, 'DENY', ?, ?)
            """, "2".repeat(32), SITE_A, ts, ts));

        // ck_era_scope: SITE with non-null registration_id rejected.
        assertThrows(DataAccessException.class, () -> jdbc.update("""
            INSERT INTO tb_event_resource_acl (
                acl_id, principal_type, principal_id, site_id, scope_type,
                registration_id, channel_registration_id, effect, created_at, updated_at
            ) VALUES (?, 'USER', 78, ?, 'SITE', ?, NULL, 'ALLOW', ?, ?)
            """, "3".repeat(32), SITE_A, REG_OLD, ts, ts));

        // ck_era_scope: DEVICE with null registration_id rejected.
        assertThrows(DataAccessException.class, () -> jdbc.update("""
            INSERT INTO tb_event_resource_acl (
                acl_id, principal_type, principal_id, site_id, scope_type,
                registration_id, channel_registration_id, effect, created_at, updated_at
            ) VALUES (?, 'USER', 78, ?, 'DEVICE', NULL, NULL, 'ALLOW', ?, ?)
            """, "4".repeat(32), SITE_A, ts, ts));

        // ck_era_scope: DEVICE with non-null channel_registration_id rejected.
        assertThrows(DataAccessException.class, () -> jdbc.update("""
            INSERT INTO tb_event_resource_acl (
                acl_id, principal_type, principal_id, site_id, scope_type,
                registration_id, channel_registration_id, effect, created_at, updated_at
            ) VALUES (?, 'USER', 78, ?, 'DEVICE', ?, ?, 'ALLOW', ?, ?)
            """, "5".repeat(32), SITE_A, REG_OLD, CH_1, ts, ts));

        // ck_era_scope: CHANNEL with null channel_registration_id rejected.
        assertThrows(DataAccessException.class, () -> jdbc.update("""
            INSERT INTO tb_event_resource_acl (
                acl_id, principal_type, principal_id, site_id, scope_type,
                registration_id, channel_registration_id, effect, created_at, updated_at
            ) VALUES (?, 'USER', 78, ?, 'CHANNEL', ?, NULL, 'ALLOW', ?, ?)
            """, "6".repeat(32), SITE_A, REG_OLD, ts, ts));
    }

    private void assertEquivalence(SessionPrincipal principal, List<ResourceTarget> targets) {
        for (ResourceTarget target : targets) {
            Decision decision = aclManager.authorize(principal, PERM_QUERY, target);
            AuthorizedScope scope = aclManager.resolveQueryScope(principal, PERM_QUERY, target.siteId());
            assertEquals(decision == Decision.ALLOW, scope.permits(target),
                "authorize() and resolveQueryScope().permits() must match for " + target);
        }
    }

    @Test
    void changingEffectTwiceWithAFixedClockDoesNotReuseThePreviousVersion() {
        String id = aclManager.grant(PrincipalType.ROLE, 1, SITE_A, ScopeType.SITE, null, null, Effect.ALLOW);
        EventResourceAclStore store = new EventResourceAclStore(jdbc);
        String original = store.findById(id).orElseThrow().updatedAt();
        aclManager.grant(PrincipalType.ROLE, 1, SITE_A, ScopeType.SITE, null, null, Effect.DENY);
        String denied = store.findById(id).orElseThrow().updatedAt();
        assertTrue(denied.compareTo(original) > 0);
        aclManager.grant(PrincipalType.ROLE, 1, SITE_A, ScopeType.SITE, null, null, Effect.ALLOW);
        String restored = store.findById(id).orElseThrow().updatedAt();
        assertTrue(restored.compareTo(denied) > 0);
        aclManager.grant(PrincipalType.ROLE, 1, SITE_A, ScopeType.SITE, null, null, Effect.ALLOW);
        assertEquals(restored, store.findById(id).orElseThrow().updatedAt());
    }

    @Test
    void wrongSessionOwnerCannotBorrowAnEnabledUsersRegistrationRights() {
        when(userService.getUserBySession(30L, "sid-30")).thenReturn(activeUser(31L, role(200L, 1)));
        when(userManager.hasActiveRolePermission(30L, PERM_QUERY)).thenReturn(true);
        aclManager.grant(PrincipalType.ROLE, 200L, SITE_A, ScopeType.SITE, null, null, Effect.ALLOW);
        SessionPrincipal principal = activePrincipal(30L, "sid-30");
        assertFalse(aclManager.isSessionActive(principal));
        assertEquals(Decision.DENY, aclManager.authorize(principal, PERM_QUERY, new ResourceTarget(SITE_A, REG_OLD, null)));
        assertEquals(ScopeMode.DENIED, aclManager.resolveQueryScope(principal, PERM_QUERY, SITE_A).mode());
    }

    @Test
    void staleExactVersionCannotModifyOrDeleteALaterIdenticalEffect() {
        String id = aclManager.grant(PrincipalType.ROLE, 1, SITE_A, ScopeType.CHANNEL, REG_OLD, CH_1, Effect.ALLOW);
        var store = new EventResourceAclStore(jdbc);
        var first = store.findById(id).orElseThrow();
        aclManager.grant(PrincipalType.ROLE, 1, SITE_A, ScopeType.CHANNEL, REG_OLD, CH_1, Effect.DENY);
        aclManager.grant(PrincipalType.ROLE, 1, SITE_A, ScopeType.CHANNEL, REG_OLD, CH_1, Effect.ALLOW);
        var current = store.findById(id).orElseThrow();
        assertEquals(0, store.updateEffect(first, "DENY", first.updatedAt()));
        assertEquals(0, store.deleteIfUnchanged(first));
        assertEquals(current, store.findById(id).orElseThrow());
    }
}
