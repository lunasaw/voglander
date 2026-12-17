CREATE TABLE IF NOT EXISTS tb_onvif_device (
    id VARCHAR(36) PRIMARY KEY,
    label VARCHAR(80) NOT NULL,
    server_id VARCHAR(128) NOT NULL,
    endpoint VARCHAR(512) NOT NULL,
    UNIQUE (server_id, endpoint)
);

INSERT OR IGNORE INTO tb_menu (id, parent_id, menu_code, menu_name, menu_type, path, component, icon, sort_order, status, permission, meta) VALUES
(306, 300, 'MediaOnvif', 'media.onvif.title', 2, '/media/onvif', '/media/onvif/index', 'mdi:cctv', 6, 1,
 'Media:Onvif:List', '{"title":"media.onvif.title","icon":"mdi:cctv","hideInMenu":false}'),
(30601, 306, 'MediaOnvifOperate', 'media.onvif.operate', 3, NULL, NULL, '', 1, 1,
 'Media:Onvif:Operate', '{"title":"media.onvif.operate","hideInMenu":true}'),
(402, 400, 'ProtocolLabOnvif', 'media.onvif.labTitle', 2, '/protocol-lab/onvif', '/protocol-lab/onvif',
 'mdi:lan-connect', 2, 1, 'Media:Onvif:List', '{"title":"media.onvif.labTitle","icon":"mdi:lan-connect","hideInMenu":false}');

INSERT OR IGNORE INTO tb_role_menu (role_id, menu_id)
SELECT 1, id FROM tb_menu WHERE menu_code IN ('MediaOnvif','MediaOnvifOperate','ProtocolLabOnvif')
  AND NOT EXISTS (SELECT 1 FROM tb_role_menu WHERE role_id = 1 AND menu_id = tb_menu.id);
