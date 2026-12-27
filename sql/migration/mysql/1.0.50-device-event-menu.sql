-- Apply after 1.0.48 and 1.0.49. Stop on any error. Never replay role grants once recorded.
-- device_event_menu_conflict means the existing navigation needs an operator review.

CREATE TABLE IF NOT EXISTS schema_migration_history (
    migration_key VARCHAR(128) PRIMARY KEY, applied_at DATETIME NOT NULL
);
SET TRANSACTION ISOLATION LEVEL SERIALIZABLE;
START TRANSACTION;

CREATE TEMPORARY TABLE IF NOT EXISTS event_menu_preflight (
    valid INTEGER NOT NULL CONSTRAINT device_event_menu_conflict CHECK (valid = 1),
    parent_id BIGINT NOT NULL, page_id BIGINT NOT NULL
);

-- Session-local scratch rows only. Never delete a role or menu.
DELETE FROM event_menu_preflight;
INSERT INTO event_menu_preflight (valid, parent_id, page_id)
SELECT CASE WHEN NOT EXISTS (SELECT 1 FROM tb_device_registration_identity d
        CROSS JOIN tb_channel_registration_identity c CROSS JOIN tb_event_resource_acl a
        CROSS JOIN tb_event_source_state s CROSS JOIN tb_event e CROSS JOIN tb_event_signal n WHERE 1=0)
    AND (SELECT count(*) FROM tb_role WHERE role_name = '系统管理员') <= 1
    AND (SELECT count(*) FROM tb_menu WHERE lower(menu_code) = 'device' OR lower(path) = '/device') <= 1
    AND (SELECT count(*) FROM tb_menu WHERE lower(menu_code) = 'deviceeventlist' OR lower(path) = '/device/events') <= 1
    AND (
        (p.id IS NOT NULL AND CAST(p.menu_code AS BINARY) = 'Device' AND CAST(p.path AS BINARY) = '/device'
         AND p.parent_id = 0 AND p.menu_type = 1 AND p.status = 1 AND COALESCE(p.permission, '') = '')
        OR (p.id IS NULL AND NOT EXISTS (SELECT 1 FROM tb_menu WHERE id = 500 OR parent_id = 500)
            AND NOT EXISTS (SELECT 1 FROM tb_role_menu WHERE menu_id = 500))
    )
    AND (
        (c.id IS NOT NULL AND CAST(c.menu_code AS BINARY) = 'DeviceEventList' AND CAST(c.path AS BINARY) = '/device/events'
         AND CAST(c.component AS BINARY) = '/device-event/list' AND CAST(c.menu_name AS BINARY) = 'deviceEvent.title'
         AND c.menu_type = 2 AND c.status = 1 AND c.parent_id = p.id AND CAST(c.permission AS BINARY) = 'Device:Device:Query'
         AND COALESCE(JSON_UNQUOTE(JSON_EXTRACT(c.meta, '$.title')), c.menu_name) = 'deviceEvent.title'
         AND COALESCE(CAST(JSON_UNQUOTE(JSON_EXTRACT(c.meta, '$.hideInMenu')) AS CHAR), 'false') IN ('false', '0'))
        OR (c.id IS NULL AND NOT EXISTS (SELECT 1 FROM tb_menu WHERE id = 503 OR parent_id = 503)
            AND NOT EXISTS (SELECT 1 FROM tb_role_menu WHERE menu_id = 503))
    )
    THEN 1 ELSE 0 END, COALESCE(p.id, 500), COALESCE(c.id, 503)
FROM (SELECT 1 AS seed) one_row
LEFT JOIN tb_menu p ON lower(p.menu_code) = 'device' OR lower(p.path) = '/device'
LEFT JOIN tb_menu c ON lower(c.menu_code) = 'deviceeventlist' OR lower(c.path) = '/device/events'
WHERE NOT EXISTS (SELECT 1 FROM schema_migration_history WHERE migration_key = '1.0.50-device-event-menu');

INSERT INTO tb_menu (id, parent_id, menu_code, menu_name, menu_type, path, component, icon, sort_order, status, permission, meta)
SELECT g.parent_id, 0, 'Device', 'device.menu', 1, '/device', '', 'mdi:cctv', 9994, 1, '',
       JSON_OBJECT('icon', 'mdi:cctv', 'title', 'device.menu', 'hideInMenu', false)
FROM event_menu_preflight g LEFT JOIN tb_menu m ON m.id = g.parent_id WHERE m.id IS NULL;

INSERT INTO tb_menu (id, parent_id, menu_code, menu_name, menu_type, path, component, icon, sort_order, status, permission, meta)
SELECT g.page_id, g.parent_id, 'DeviceEventList', 'deviceEvent.title', 2, '/device/events', '/device-event/list',
       'mdi:bell-ring-outline', 3, 1, 'Device:Device:Query',
       JSON_OBJECT('icon', 'mdi:bell-ring-outline', 'title', 'deviceEvent.title', 'hideInMenu', false)
FROM event_menu_preflight g LEFT JOIN tb_menu m ON m.id = g.page_id WHERE m.id IS NULL;

-- An existing query grant alone must never grant the new menu.
INSERT INTO tb_role_menu (role_id, menu_id)
SELECT r.id, g.page_id FROM event_menu_preflight g
JOIN tb_role r ON r.role_name = '系统管理员' AND r.status = 1
LEFT JOIN tb_role_menu rm ON rm.role_id = r.id AND rm.menu_id = g.page_id
WHERE rm.id IS NULL;

INSERT INTO tb_role_menu (role_id, menu_id)
SELECT r.id, g.parent_id FROM event_menu_preflight g
JOIN tb_role_menu child ON child.menu_id = g.page_id
JOIN tb_role r ON r.id = child.role_id
LEFT JOIN tb_role_menu parent_link ON parent_link.role_id = r.id AND parent_link.menu_id = g.parent_id
WHERE parent_link.id IS NULL;

INSERT INTO schema_migration_history (migration_key, applied_at)
SELECT '1.0.50-device-event-menu', CURRENT_TIMESTAMP FROM event_menu_preflight;

DELETE FROM event_menu_preflight;
COMMIT;
