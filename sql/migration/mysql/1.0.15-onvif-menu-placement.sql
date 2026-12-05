-- Keep the route, menu ID and permissions; move the existing page below Device.
UPDATE tb_menu AS child
JOIN tb_menu AS parent ON parent.menu_code = 'Device' AND parent.menu_type = 1
SET child.parent_id = parent.id, child.sort_order = 2
WHERE child.menu_code = 'MediaOnvif' AND child.parent_id = 300;

-- The directory has no operational permission. Retain visibility for ONVIF-only roles.
INSERT IGNORE INTO tb_role_menu (role_id, menu_id)
SELECT DISTINCT grant_row.role_id, parent.id
FROM tb_role_menu grant_row
JOIN tb_menu child ON child.id = grant_row.menu_id AND child.menu_code = 'MediaOnvif'
JOIN tb_menu parent ON parent.id = child.parent_id AND parent.menu_code = 'Device' AND parent.menu_type = 1
WHERE COALESCE(parent.permission, '') = '';
