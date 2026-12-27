package io.github.lunasaw.voglander.repository.event;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;

/**
 * Tri-dialect JDBC store for historical registration resource ACL rules ({@code tb_event_resource_acl}).
 * Batches role-ID lookups to stay well below SQLite / MySQL / PostgreSQL parameter limits.
 */
@Repository
public class EventResourceAclStore {

    private static final int ROLE_BATCH_SIZE = 100;

    public record AclRuleRow(
        String aclId,
        String principalType,
        long principalId,
        String siteId,
        String scopeType,
        String registrationId,
        String channelRegistrationId,
        String effect,
        String createdAt,
        String updatedAt
    ) {}

    private static final String SELECT_ACL = """
        SELECT acl_id, principal_type, principal_id, site_id, scope_type,
               registration_id, channel_registration_id, effect, created_at, updated_at
        FROM tb_event_resource_acl
        """;

    private static final RowMapper<AclRuleRow> ACL_MAPPER = (rs, i) -> new AclRuleRow(
        rs.getString(1),
        rs.getString(2),
        rs.getLong(3),
        rs.getString(4),
        rs.getString(5),
        rs.getString(6),
        rs.getString(7),
        rs.getString(8),
        rs.getString(9),
        rs.getString(10)
    );

    private final JdbcTemplate jdbc;

    public EventResourceAclStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public int insert(AclRuleRow row) {
        return jdbc.update("""
            INSERT INTO tb_event_resource_acl (
                acl_id, principal_type, principal_id, site_id, scope_type,
                registration_id, channel_registration_id, effect, created_at, updated_at
            ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            """,
            row.aclId(), row.principalType(), row.principalId(), row.siteId(), row.scopeType(),
            row.registrationId(), row.channelRegistrationId(), row.effect(), row.createdAt(), row.updatedAt());
    }

    public Optional<AclRuleRow> findByUniqueKey(String principalType, long principalId, String siteId,
                                                String scopeType, String registrationId, String channelRegistrationId) {
        String registrationRef = registrationId == null ? "" : registrationId;
        String channelRegistrationRef = channelRegistrationId == null ? "" : channelRegistrationId;
        return jdbc.query(
            SELECT_ACL + """
                 WHERE principal_type = ? AND principal_id = ? AND site_id = ? AND scope_type = ?
                   AND registration_ref = ? AND channel_registration_ref = ?
                """,
            ACL_MAPPER,
            principalType, principalId, siteId, scopeType, registrationRef, channelRegistrationRef
        ).stream().findFirst();
    }

    public Optional<AclRuleRow> findById(String aclId) {
        return jdbc.query(SELECT_ACL + " WHERE acl_id = ?", ACL_MAPPER, aclId).stream().findFirst();
    }

    private static final String MATCH_VERSION = """
        WHERE acl_id = ? AND principal_type = ? AND principal_id = ? AND site_id = ?
          AND scope_type = ? AND registration_ref = COALESCE(?, '') AND channel_registration_ref = COALESCE(?, '')
          AND effect = ? AND updated_at = ?
        """;

    public int updateEffect(AclRuleRow expected, String effect, String updatedAt) {
        return jdbc.update("UPDATE tb_event_resource_acl SET effect = ?, updated_at = ? " + MATCH_VERSION,
            effect, updatedAt, expected.aclId(), expected.principalType(), expected.principalId(), expected.siteId(),
            expected.scopeType(), expected.registrationId(), expected.channelRegistrationId(),
            expected.effect(), expected.updatedAt());
    }

    public int deleteIfUnchanged(AclRuleRow expected) {
        return jdbc.update("DELETE FROM tb_event_resource_acl " + MATCH_VERSION,
            expected.aclId(), expected.principalType(), expected.principalId(), expected.siteId(),
            expected.scopeType(), expected.registrationId(), expected.channelRegistrationId(),
            expected.effect(), expected.updatedAt());
    }

    public List<AclRuleRow> listSite(String siteId) {
        return jdbc.query(SELECT_ACL + " WHERE site_id = ? ORDER BY acl_id", ACL_MAPPER, siteId);
    }

    /**
     * Queries ACL rules matching the user or any enabled role for a specific historical registration target.
     * Channel-scoped rules are matched ONLY when {@code channelRegistrationId != null}.
     */
    public List<AclRuleRow> findMatchingForTarget(String siteId, long userId, Collection<Long> roleIds,
                                                  String registrationId, String channelRegistrationId) {
        Map<String, AclRuleRow> results = new LinkedHashMap<>();
        String scopeFilter;
        List<Object> scopeParams;
        if (channelRegistrationId == null) {
            scopeFilter = "(scope_type = 'SITE' OR (scope_type = 'DEVICE' AND registration_id = ?))";
            scopeParams = List.of(registrationId);
        } else {
            scopeFilter = "(scope_type = 'SITE' OR (scope_type = 'DEVICE' AND registration_id = ?) "
                + "OR (scope_type = 'CHANNEL' AND registration_id = ? AND channel_registration_id = ?))";
            scopeParams = List.of(registrationId, registrationId, channelRegistrationId);
        }

        List<Object> userArgs = new ArrayList<>();
        userArgs.add(siteId);
        userArgs.add(userId);
        userArgs.addAll(scopeParams);
        for (AclRuleRow row : jdbc.query(
                SELECT_ACL + " WHERE site_id = ? AND principal_type = 'USER' AND principal_id = ? AND " + scopeFilter,
                ACL_MAPPER, userArgs.toArray())) {
            results.put(row.aclId(), row);
        }

        List<Long> distinctRoles = distinctPositiveRoleIds(roleIds);
        for (int start = 0; start < distinctRoles.size(); start += ROLE_BATCH_SIZE) {
            List<Long> batch = distinctRoles.subList(start, Math.min(start + ROLE_BATCH_SIZE, distinctRoles.size()));
            String placeholders = String.join(",", Collections.nCopies(batch.size(), "?"));
            List<Object> roleArgs = new ArrayList<>();
            roleArgs.add(siteId);
            roleArgs.addAll(batch);
            roleArgs.addAll(scopeParams);
            for (AclRuleRow row : jdbc.query(
                    SELECT_ACL + " WHERE site_id = ? AND principal_type = 'ROLE' AND principal_id IN ("
                        + placeholders + ") AND " + scopeFilter,
                    ACL_MAPPER, roleArgs.toArray())) {
                results.put(row.aclId(), row);
            }
        }
        return new ArrayList<>(results.values());
    }

    /**
     * Queries all ACL rules in {@code siteId} applying to the user or any enabled role,
     * used to materialize {@code EventResourceAuthorizer.AuthorizedScope}.
     */
    public List<AclRuleRow> findAllForPrincipalsInSite(String siteId, long userId, Collection<Long> roleIds) {
        Map<String, AclRuleRow> results = new LinkedHashMap<>();
        for (AclRuleRow row : jdbc.query(
                SELECT_ACL + " WHERE site_id = ? AND principal_type = 'USER' AND principal_id = ? ORDER BY acl_id",
                ACL_MAPPER, siteId, userId)) {
            results.put(row.aclId(), row);
        }

        List<Long> distinctRoles = distinctPositiveRoleIds(roleIds);
        for (int start = 0; start < distinctRoles.size(); start += ROLE_BATCH_SIZE) {
            List<Long> batch = distinctRoles.subList(start, Math.min(start + ROLE_BATCH_SIZE, distinctRoles.size()));
            String placeholders = String.join(",", Collections.nCopies(batch.size(), "?"));
            List<Object> args = new ArrayList<>();
            args.add(siteId);
            args.addAll(batch);
            for (AclRuleRow row : jdbc.query(
                    SELECT_ACL + " WHERE site_id = ? AND principal_type = 'ROLE' AND principal_id IN ("
                        + placeholders + ") ORDER BY acl_id",
                    ACL_MAPPER, args.toArray())) {
                results.put(row.aclId(), row);
            }
        }
        return new ArrayList<>(results.values());
    }

    private static List<Long> distinctPositiveRoleIds(Collection<Long> roleIds) {
        if (roleIds == null || roleIds.isEmpty()) {
            return List.of();
        }
        return roleIds.stream()
            .filter(id -> id != null && id >= 1)
            .distinct()
            .toList();
    }
}
