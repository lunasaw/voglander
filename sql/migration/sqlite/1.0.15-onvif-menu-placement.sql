-- Keep the route, menu ID and permissions; move the existing page below Device.
UPDATE tb_menu
SET parent_id = (SELECT id FROM tb_menu WHERE menu_code = 'Device' AND menu_type = 1), sort_order = 2
WHERE menu_code = 'MediaOnvif' AND parent_id = 300
  AND EXISTS (SELECT 1 FROM tb_menu WHERE menu_code = 'Device' AND menu_type = 1);

-- The directory has no operational permission. Retain visibility for ONVIF-only roles.
INSERT OR IGNORE INTO tb_role_menu (role_id, menu_id)
SELECT DISTINCT grant_row.role_id, parent.id
FROM tb_role_menu grant_row
JOIN tb_menu child ON child.id = grant_row.menu_id AND child.menu_code = 'MediaOnvif'
JOIN tb_menu parent ON parent.id = child.parent_id AND parent.menu_code = 'Device' AND parent.menu_type = 1
WHERE COALESCE(parent.permission, '') = ''
  AND NOT EXISTS (SELECT 1 FROM tb_role_menu WHERE role_id = grant_row.role_id AND menu_id = parent.id);
