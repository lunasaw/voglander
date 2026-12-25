-- 1.0.47 Retire built-in Protocol Lab menus and role-menu grants (handed off to lunasaw/device-simulator).
-- Preserves all production menus including MediaOnvif (306) and MediaOnvifOperate (30601).
DELETE FROM tb_role_menu
WHERE menu_id IN (
    SELECT id FROM tb_menu
    WHERE menu_code IN ('ProtocolLab', 'ProtocolLabGb28181', 'ProtocolLabOnvif')
);

DELETE FROM tb_menu
WHERE menu_code IN ('ProtocolLab', 'ProtocolLabGb28181', 'ProtocolLabOnvif');
