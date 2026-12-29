-- 1.0.56 Device Perception Events: default site access for the system administrator.
-- Backfill existing sites and keep the default for future registrations and role changes.
-- ON CONFLICT preserves an explicit DENY row protected by uq_era_rule.

INSERT INTO tb_event_resource_acl (
    acl_id, principal_type, principal_id, site_id, scope_type,
    registration_id, channel_registration_id, effect, created_at, updated_at
)
SELECT md5(pg_backend_pid()::text || clock_timestamp()::text || random()::text),
       'ROLE', r.id, sites.site_id, 'SITE',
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
JOIN tb_role r ON r.role_name = '系统管理员' AND r.status = 1
ON CONFLICT (principal_type, principal_id, site_id, scope_type, registration_ref, channel_registration_ref)
DO NOTHING;

CREATE OR REPLACE FUNCTION maintain_event_admin_acl_after_registration()
RETURNS trigger
LANGUAGE plpgsql
SET search_path = pg_catalog, public
AS $function$
BEGIN
    INSERT INTO tb_event_resource_acl (
        acl_id, principal_type, principal_id, site_id, scope_type,
        registration_id, channel_registration_id, effect, created_at, updated_at
    )
    SELECT md5(pg_backend_pid()::text || clock_timestamp()::text || random()::text),
           'ROLE', r.id, NEW.site_id, 'SITE',
           NULL, NULL, 'ALLOW', NEW.created_at, NEW.updated_at
    FROM tb_role r
    WHERE r.role_name = '系统管理员' AND r.status = 1
    ON CONFLICT (principal_type, principal_id, site_id, scope_type, registration_ref, channel_registration_ref)
    DO NOTHING;
    RETURN NEW;
END;
$function$;

CREATE OR REPLACE FUNCTION maintain_event_admin_acl_after_role_insert()
RETURNS trigger
LANGUAGE plpgsql
SET search_path = pg_catalog, public
AS $function$
BEGIN
    IF NEW.role_name = '系统管理员' AND NEW.status = 1 THEN
        INSERT INTO tb_event_resource_acl (
            acl_id, principal_type, principal_id, site_id, scope_type,
            registration_id, channel_registration_id, effect, created_at, updated_at
        )
        SELECT md5(pg_backend_pid()::text || clock_timestamp()::text || random()::text),
               'ROLE', NEW.id, sites.site_id, 'SITE',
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
        ON CONFLICT (principal_type, principal_id, site_id, scope_type, registration_ref, channel_registration_ref)
        DO NOTHING;
    END IF;
    RETURN NEW;
END;
$function$;

CREATE OR REPLACE FUNCTION maintain_event_admin_acl_after_role_enable()
RETURNS trigger
LANGUAGE plpgsql
SET search_path = pg_catalog, public
AS $function$
BEGIN
    IF NEW.role_name = '系统管理员' AND NEW.status = 1
       AND (OLD.role_name IS DISTINCT FROM NEW.role_name OR OLD.status IS DISTINCT FROM NEW.status) THEN
        INSERT INTO tb_event_resource_acl (
            acl_id, principal_type, principal_id, site_id, scope_type,
            registration_id, channel_registration_id, effect, created_at, updated_at
        )
        SELECT md5(pg_backend_pid()::text || clock_timestamp()::text || random()::text),
               'ROLE', NEW.id, sites.site_id, 'SITE',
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
        ON CONFLICT (principal_type, principal_id, site_id, scope_type, registration_ref, channel_registration_ref)
        DO NOTHING;
    END IF;
    RETURN NEW;
END;
$function$;

DO $migration$
BEGIN
    IF NOT EXISTS (
        SELECT 1 FROM pg_trigger
        WHERE tgrelid = 'tb_device_registration_identity'::regclass
          AND tgname = 'trg_event_admin_acl_after_registration_insert'
    ) THEN
        CREATE TRIGGER trg_event_admin_acl_after_registration_insert
        AFTER INSERT ON tb_device_registration_identity
        FOR EACH ROW EXECUTE FUNCTION maintain_event_admin_acl_after_registration();
    END IF;
    IF NOT EXISTS (
        SELECT 1 FROM pg_trigger
        WHERE tgrelid = 'tb_role'::regclass
          AND tgname = 'trg_event_admin_acl_after_role_insert'
    ) THEN
        CREATE TRIGGER trg_event_admin_acl_after_role_insert
        AFTER INSERT ON tb_role
        FOR EACH ROW EXECUTE FUNCTION maintain_event_admin_acl_after_role_insert();
    END IF;
    IF NOT EXISTS (
        SELECT 1 FROM pg_trigger
        WHERE tgrelid = 'tb_role'::regclass
          AND tgname = 'trg_event_admin_acl_after_role_enable'
    ) THEN
        CREATE TRIGGER trg_event_admin_acl_after_role_enable
        AFTER UPDATE OF role_name, status ON tb_role
        FOR EACH ROW EXECUTE FUNCTION maintain_event_admin_acl_after_role_enable();
    END IF;
END;
$migration$;
