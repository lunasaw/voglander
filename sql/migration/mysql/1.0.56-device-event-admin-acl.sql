-- 1.0.56 Device Perception Events: default site access for the system administrator.
-- Backfill existing sites and keep the default for future registrations and role changes.
-- INSERT IGNORE preserves an explicit DENY row protected by uq_era_rule.

INSERT IGNORE INTO tb_event_resource_acl (
    acl_id, principal_type, principal_id, site_id, scope_type,
    registration_id, channel_registration_id, effect, created_at, updated_at
)
SELECT LOWER(HEX(RANDOM_BYTES(16))), 'ROLE', r.id, sites.site_id, 'SITE',
       NULL, NULL, 'ALLOW', sites.updated_at, sites.updated_at
FROM (
    SELECT site_id, MIN(updated_at) AS updated_at
    FROM (
        SELECT site_id, updated_at FROM tb_device_registration_identity
        UNION ALL
        SELECT site_id, updated_at FROM tb_event_source_state
    ) registered_sites
    GROUP BY site_id
) sites
JOIN tb_role r ON r.role_name = '系统管理员' AND r.status = 1;

DELIMITER $$

CREATE TRIGGER /*!80029 IF NOT EXISTS */ trg_event_admin_acl_after_registration_insert
AFTER INSERT ON tb_device_registration_identity
FOR EACH ROW
BEGIN
    INSERT IGNORE INTO tb_event_resource_acl (
        acl_id, principal_type, principal_id, site_id, scope_type,
        registration_id, channel_registration_id, effect, created_at, updated_at
    )
    SELECT LOWER(HEX(RANDOM_BYTES(16))), 'ROLE', r.id, NEW.site_id, 'SITE',
           NULL, NULL, 'ALLOW', NEW.created_at, NEW.updated_at
    FROM tb_role r
    WHERE r.role_name = '系统管理员' AND r.status = 1;
END$$

CREATE TRIGGER /*!80029 IF NOT EXISTS */ trg_event_admin_acl_after_role_insert
AFTER INSERT ON tb_role
FOR EACH ROW
BEGIN
    IF NEW.role_name = '系统管理员' AND NEW.status = 1 THEN
        INSERT IGNORE INTO tb_event_resource_acl (
            acl_id, principal_type, principal_id, site_id, scope_type,
            registration_id, channel_registration_id, effect, created_at, updated_at
        )
        SELECT LOWER(HEX(RANDOM_BYTES(16))), 'ROLE', NEW.id, sites.site_id, 'SITE',
               NULL, NULL, 'ALLOW', sites.updated_at, sites.updated_at
        FROM (
            SELECT site_id, MIN(updated_at) AS updated_at
            FROM (
                SELECT site_id, updated_at FROM tb_device_registration_identity
                UNION ALL
                SELECT site_id, updated_at FROM tb_event_source_state
            ) registered_sites
            GROUP BY site_id
        ) sites;
    END IF;
END$$

CREATE TRIGGER /*!80029 IF NOT EXISTS */ trg_event_admin_acl_after_role_enable
AFTER UPDATE ON tb_role
FOR EACH ROW
BEGIN
    IF NEW.role_name = '系统管理员' AND NEW.status = 1
       AND (NOT (OLD.role_name <=> NEW.role_name) OR NOT (OLD.status <=> NEW.status)) THEN
        INSERT IGNORE INTO tb_event_resource_acl (
            acl_id, principal_type, principal_id, site_id, scope_type,
            registration_id, channel_registration_id, effect, created_at, updated_at
        )
        SELECT LOWER(HEX(RANDOM_BYTES(16))), 'ROLE', NEW.id, sites.site_id, 'SITE',
               NULL, NULL, 'ALLOW', sites.updated_at, sites.updated_at
        FROM (
            SELECT site_id, MIN(updated_at) AS updated_at
            FROM (
                SELECT site_id, updated_at FROM tb_device_registration_identity
                UNION ALL
                SELECT site_id, updated_at FROM tb_event_source_state
            ) registered_sites
            GROUP BY site_id
        ) sites;
    END IF;
END$$

DELIMITER ;
