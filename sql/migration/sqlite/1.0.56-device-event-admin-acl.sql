-- 1.0.56 Device Perception Events: default site access for the system administrator.
--
-- The event API keeps menu/function permissions separate from historical resource ACL.
-- Give only the built-in system-administrator role a site-level ALLOW for sites that
-- already have event registrations, then keep that default for future registrations.
-- Explicit DENY rows still win because INSERT OR IGNORE preserves an existing rule.

INSERT OR IGNORE INTO tb_event_resource_acl (
    acl_id, principal_type, principal_id, site_id, scope_type,
    registration_id, channel_registration_id, effect, created_at, updated_at
)
SELECT lower(hex(randomblob(16))), 'ROLE', r.id, sites.site_id, 'SITE',
       NULL, NULL, 'ALLOW', sites.updated_at, sites.updated_at
FROM (
    SELECT site_id, MIN(updated_at) AS updated_at
    FROM (
        SELECT site_id, updated_at FROM tb_device_registration_identity
        UNION ALL
        SELECT site_id, updated_at FROM tb_event_source_state
    )
    GROUP BY site_id
) sites
JOIN tb_role r ON r.role_name = '系统管理员' AND r.status = 1;
@@

CREATE TRIGGER IF NOT EXISTS trg_event_admin_acl_after_registration_insert
AFTER INSERT ON tb_device_registration_identity
WHEN EXISTS (SELECT 1 FROM tb_role WHERE role_name = '系统管理员' AND status = 1)
BEGIN
    INSERT OR IGNORE INTO tb_event_resource_acl (
        acl_id, principal_type, principal_id, site_id, scope_type,
        registration_id, channel_registration_id, effect, created_at, updated_at
    )
    SELECT lower(hex(randomblob(16))), 'ROLE', r.id, NEW.site_id, 'SITE',
           NULL, NULL, 'ALLOW', NEW.created_at, NEW.updated_at
    FROM tb_role r
    WHERE r.role_name = '系统管理员' AND r.status = 1;
END;
@@

CREATE TRIGGER IF NOT EXISTS trg_event_admin_acl_after_role_insert
AFTER INSERT ON tb_role
WHEN NEW.role_name = '系统管理员' AND NEW.status = 1
BEGIN
    INSERT OR IGNORE INTO tb_event_resource_acl (
        acl_id, principal_type, principal_id, site_id, scope_type,
        registration_id, channel_registration_id, effect, created_at, updated_at
    )
    SELECT lower(hex(randomblob(16))), 'ROLE', NEW.id, sites.site_id, 'SITE',
           NULL, NULL, 'ALLOW', sites.updated_at, sites.updated_at
    FROM (
        SELECT site_id, MIN(updated_at) AS updated_at
        FROM (
            SELECT site_id, updated_at FROM tb_device_registration_identity
            UNION ALL
            SELECT site_id, updated_at FROM tb_event_source_state
        )
        GROUP BY site_id
    ) sites;
END;
@@

CREATE TRIGGER IF NOT EXISTS trg_event_admin_acl_after_role_enable
AFTER UPDATE OF role_name, status ON tb_role
WHEN NEW.role_name = '系统管理员' AND NEW.status = 1
BEGIN
    INSERT OR IGNORE INTO tb_event_resource_acl (
        acl_id, principal_type, principal_id, site_id, scope_type,
        registration_id, channel_registration_id, effect, created_at, updated_at
    )
    SELECT lower(hex(randomblob(16))), 'ROLE', NEW.id, sites.site_id, 'SITE',
           NULL, NULL, 'ALLOW', sites.updated_at, sites.updated_at
    FROM (
        SELECT site_id, MIN(updated_at) AS updated_at
        FROM (
            SELECT site_id, updated_at FROM tb_device_registration_identity
            UNION ALL
            SELECT site_id, updated_at FROM tb_event_source_state
        )
        GROUP BY site_id
    ) sites;
END;
@@
