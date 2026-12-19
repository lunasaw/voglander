-- 1.0.10 级联菜单转移至设备管理，任务菜单使用 800 系列。
-- 仅在停写、备份并验证恢复后执行。须在外层事务内执行，命令行使用 sqlite3 -bail，失败即回滚。
-- 连接私有计划表。id 为全量库目标，source_id 为应有的旧记录，NULL 只允许整组缺失。
CREATE TEMPORARY TABLE IF NOT EXISTS temp.vog_menu_plan (
    id BIGINT PRIMARY KEY, parent_id BIGINT, menu_code VARCHAR(64), menu_name VARCHAR(255), menu_type INTEGER,
    path VARCHAR(255), component VARCHAR(255), icon VARCHAR(255), sort_order INTEGER, status INTEGER,
    permission VARCHAR(255), meta VARCHAR(512), source_id BIGINT, source_parent BIGINT, source_path VARCHAR(255)
);
-- 冲突才重复写入 0，由唯一键中止执行，避免依赖可关闭的 CHECK。
CREATE TEMPORARY TABLE IF NOT EXISTS temp.vog_menu_guard (conflict_key INTEGER UNIQUE);
DELETE FROM temp.vog_menu_plan;
DELETE FROM temp.vog_menu_guard WHERE conflict_key IS NOT -1;
INSERT INTO temp.vog_menu_guard VALUES (0);
SAVEPOINT menu_110;
INSERT INTO temp.vog_menu_plan (id, parent_id, menu_code, menu_name, menu_type, path, component, icon, sort_order,
                           status, permission, meta)
VALUES
(500, 0, 'Device', 'device.menu', 1, '/device', '', '', 0, 1, '', NULL),
(600, 0, 'Cascade', 'cascade.title', 1, '/cascade', '', '', 0, 1, '', NULL),
(601, 500, 'CascadePlatform', 'cascade.platform.title', 2, '/device/cascade/platform', '/cascade/platform/list',
 'mdi:server-network-outline', 3, 1, 'Cascade:Platform:List',
 '{"icon": "mdi:server-network-outline", "title": "cascade.platform.title", "hideInMenu": false}'),
(602, 500, 'CascadeChannel', 'cascade.channel.title', 2, '/device/cascade/channel', '/cascade/channel/list',
 'mdi:swap-horizontal', 4, 1, 'Cascade:Channel:List',
 '{"icon": "mdi:swap-horizontal", "title": "cascade.channel.title", "hideInMenu": false}');

INSERT INTO temp.vog_menu_plan (id, parent_id, menu_code, menu_name, menu_type, path, component, icon, sort_order,
                               status, permission, meta)
VALUES
(60101, 601, 'CascadePlatformCreate', 'cascade.platform.create', 3, null, null, '', 1, 1, 'Cascade:Platform:Create',
 '{"title": "cascade.platform.create", "hideInMenu": true}'),
(60102, 601, 'CascadePlatformEdit', 'cascade.platform.edit', 3, null, null, '', 2, 1, 'Cascade:Platform:Edit',
 '{"title": "cascade.platform.edit", "hideInMenu": true}'),
(60103, 601, 'CascadePlatformDelete', 'cascade.platform.delete', 3, null, null, '', 3, 1, 'Cascade:Platform:Delete',
 '{"title": "cascade.platform.delete", "hideInMenu": true}'),
(60104, 601, 'CascadePlatformStatus', 'cascade.platform.status', 3, null, null, '', 4, 1, 'Cascade:Platform:Status',
 '{"title": "cascade.platform.status", "hideInMenu": true}'),
(60201, 602, 'CascadeChannelCreate', 'cascade.channel.create', 3, null, null, '', 1, 1, 'Cascade:Channel:Create',
 '{"title": "cascade.channel.create", "hideInMenu": true}'),
(60202, 602, 'CascadeChannelEdit', 'cascade.channel.edit', 3, null, null, '', 2, 1, 'Cascade:Channel:Edit',
 '{"title": "cascade.channel.edit", "hideInMenu": true}'),
(60203, 602, 'CascadeChannelDelete', 'cascade.channel.delete', 3, null, null, '', 3, 1, 'Cascade:Channel:Delete',
 '{"title": "cascade.channel.delete", "hideInMenu": true}');

INSERT INTO temp.vog_menu_plan (id, parent_id, menu_code, menu_name, menu_type, path, component, icon, sort_order,
                                status, permission, meta)
VALUES
(800, 0, 'TaskManagement', 'task.management.title', 1, '/task', 'BasicLayout', 'lucide:list-checks', 6, 1, '',
 '{"icon": "lucide:list-checks", "title": "task.management.title", "order": 6}'),
(801, 800, 'TaskCenter', 'task.center.title', 2, '/task/center', '/task/center/list', 'lucide:activity', 1, 1,
 'Task:Query', '{"icon": "lucide:activity", "title": "task.center.title"}'),
(80101, 801, 'TaskQuery', 'task.action.query', 3, NULL, NULL, '', 1, 1, 'Task:Query',
 '{"title": "task.action.query", "hideInMenu": true}'),
(80102, 801, 'TaskControl', 'task.action.control', 3, NULL, NULL, '', 2, 1, 'Task:Control',
 '{"title": "task.action.control", "hideInMenu": true}');

UPDATE temp.vog_menu_plan SET source_id = id, source_parent = parent_id, source_path = path
WHERE id <> 600 OR EXISTS (SELECT 1 FROM tb_menu WHERE menu_code = 'Cascade');
UPDATE temp.vog_menu_plan SET source_id = NULL WHERE id IN (601, 602, 60101, 60102, 60103, 60104, 60201, 60202, 60203)
    AND NOT EXISTS (SELECT 1 FROM tb_menu WHERE menu_code IN ('Cascade', 'CascadePlatform'));
UPDATE temp.vog_menu_plan SET source_id = NULL WHERE id IN (800, 801, 80101, 80102)
    AND NOT EXISTS (SELECT 1 FROM tb_menu WHERE menu_code = 'TaskManagement');
UPDATE temp.vog_menu_plan SET source_parent = 600, source_path = substr(path, 8)
WHERE id IN (601, 602) AND EXISTS (SELECT 1 FROM temp.vog_menu_plan WHERE id = 600 AND source_id = 600);
UPDATE temp.vog_menu_plan SET source_id = CASE id WHEN 800 THEN 600 WHEN 801 THEN 601 WHEN 80101 THEN 60101 ELSE 60102 END,
    source_parent = CASE parent_id WHEN 800 THEN 600 WHEN 801 THEN 601 ELSE 0 END
WHERE id IN (800, 801, 80101, 80102) AND EXISTS (SELECT 1 FROM tb_menu WHERE id = 600 AND menu_code = 'TaskManagement');

-- 预检时解析所有目标列，双向核对菜单归属、父子关系及孤立授权，整份计划通过才写入 1。
INSERT INTO temp.vog_menu_guard
SELECT CASE WHEN count(*) = 15 THEN 1 ELSE 0 END FROM temp.vog_menu_plan
UNION ALL
SELECT 0 FROM temp.vog_menu_guard WHERE conflict_key = -1
UNION ALL
SELECT CASE WHEN m.id = p.source_id AND m.parent_id = p.source_parent AND m.menu_type = p.menu_type
    AND m.status IN (0, 1)
    AND m.menu_code = p.menu_code AND m.permission = p.permission
    AND m.path IS p.source_path AND m.component IS p.component THEN NULL ELSE 0 END
FROM (SELECT id, parent_id, menu_code, menu_name, menu_type, path, component, icon, sort_order, status, permission, meta
      FROM tb_menu) m LEFT JOIN temp.vog_menu_plan p ON LOWER(TRIM(m.menu_code)) = LOWER(p.menu_code)
WHERE p.id IS NOT NULL OR m.id IN (500, 600, 601, 602, 60101, 60102, 60103, 60104, 60201, 60202, 60203, 800, 801, 80101, 80102)
    OR m.parent_id IN (600, 601, 602, 60101, 60102, 60103, 60104, 60201, 60202, 60203, 800, 801, 80101, 80102)
UNION ALL
SELECT 0 FROM temp.vog_menu_plan p LEFT JOIN tb_menu m ON m.id = p.source_id AND m.menu_code = p.menu_code
WHERE p.source_id IS NOT NULL AND m.id IS NULL
-- 路径排除已确认的源行；名称仅校验本步新增菜单和按钮。两者均按菜单列原值比较。
UNION ALL
SELECT 0 FROM tb_menu m JOIN temp.vog_menu_plan p
    ON (p.id IN (601, 602, 800, 801) AND m.path = p.path AND (p.source_id IS NULL OR m.id <> p.source_id))
    OR (p.id NOT IN (500, 600) AND p.source_id IS NULL AND m.menu_name = p.menu_name)
UNION ALL
SELECT 0 FROM (SELECT role_id, menu_id FROM tb_role_menu) r LEFT JOIN tb_menu m ON r.menu_id = m.id
WHERE m.id IS NULL AND r.menu_id IN (500, 600, 601, 602, 60101, 60102, 60103, 60104, 60201, 60202, 60203, 800, 801, 80101, 80102)
UNION ALL
SELECT 0 FROM tb_menu c JOIN tb_menu d ON d.id = 500
WHERE c.menu_code = 'Cascade' AND c.status <> d.status;

CREATE TEMP TABLE IF NOT EXISTS temp.vog_expected_roles (role_id INTEGER, menu_id INTEGER);
DELETE FROM temp.vog_expected_roles;
INSERT INTO temp.vog_expected_roles (role_id, menu_id)
SELECT r.role_id, CASE WHEN p.id = 600 THEN 500 ELSE p.id END AS menu_id
FROM tb_role_menu r JOIN temp.vog_menu_plan p ON r.menu_id = p.source_id
UNION SELECT 1, id FROM temp.vog_menu_plan WHERE id NOT IN (500, 600) AND source_id IS NULL;

-- 所有菜单及授权变更只读取有效计划。缺少临时表或未通过预检时，视图无法供数。
CREATE TEMP VIEW IF NOT EXISTS temp.vog_ready_menu AS
SELECT p.* FROM temp.vog_menu_plan p JOIN temp.vog_menu_guard g ON g.conflict_key = 1
    CROSS JOIN (SELECT count(*) FROM temp.vog_expected_roles);
-- 只移动经校验的四条旧任务记录及对应授权，保留原有状态、自定义字段和撤权。
UPDATE tb_role_menu SET menu_id = p.id FROM temp.vog_ready_menu p
WHERE menu_id = p.source_id AND p.source_id <> p.id;
UPDATE tb_menu SET id = p.id, parent_id = p.parent_id FROM temp.vog_ready_menu p
WHERE tb_menu.id = p.source_id AND p.source_id <> p.id;

-- 仅旧级联目录要合并至无权限的设备目录。先去重同一角色的目录关系，页面和按钮原位保留。
UPDATE tb_menu SET parent_id = 500, path = CASE id WHEN 601 THEN '/device/cascade/platform' ELSE '/device/cascade/channel' END,
    sort_order = CASE WHEN id = 601 AND sort_order = 1 THEN 3 WHEN id = 602 AND sort_order = 2 THEN 4 ELSE sort_order END
WHERE id IN (SELECT id FROM temp.vog_ready_menu WHERE source_parent = 600 AND parent_id = 500);
DELETE FROM tb_role_menu WHERE menu_id = 600 AND role_id IN (SELECT role_id FROM tb_role_menu WHERE menu_id = 500)
    AND EXISTS (SELECT 1 FROM temp.vog_ready_menu WHERE id = 600 AND source_id = 600);
UPDATE tb_role_menu SET menu_id = 500 WHERE menu_id = 600
    AND EXISTS (SELECT 1 FROM temp.vog_ready_menu WHERE id = 600 AND source_id = 600);
DELETE FROM tb_menu WHERE id = 600 AND menu_code = 'Cascade'
    AND EXISTS (SELECT 1 FROM temp.vog_ready_menu WHERE id = 600)
    AND NOT EXISTS (SELECT 1 FROM tb_menu WHERE parent_id = 600)
    AND NOT EXISTS (SELECT 1 FROM tb_role_menu WHERE menu_id = 600);

-- 只为首次安装的整组写入种子与管理员关系，重跑不补回已撤销的授权。
INSERT INTO tb_menu (id, parent_id, menu_code, menu_name, menu_type, path, component, icon, sort_order,
                     status, permission, meta)
SELECT id, parent_id, menu_code, menu_name, menu_type, path, component, icon, sort_order, status, permission, meta
FROM temp.vog_ready_menu WHERE id IN (601, 602, 60101, 60102, 60103, 60104, 60201, 60202, 60203, 800, 801, 80101, 80102) AND source_id IS NULL;
INSERT INTO tb_role_menu (role_id, menu_id)
SELECT 1, id FROM temp.vog_ready_menu WHERE id NOT IN (500, 600) AND source_id IS NULL;

-- 全部核验通过才写入 3。即使业务表缺失或字段解析失败，最终回滚也只依赖临时标记。
INSERT INTO temp.vog_menu_guard
SELECT 3 WHERE EXISTS (SELECT 1 FROM temp.vog_ready_menu)
    -- 原授权不得缺失，也不能额外增加同组授权。
    AND NOT EXISTS (SELECT role_id, menu_id FROM temp.vog_expected_roles EXCEPT SELECT role_id, menu_id FROM tb_role_menu)
    AND (SELECT count(*) FROM tb_role_menu WHERE menu_id IN (SELECT id FROM temp.vog_ready_menu))
        = (SELECT count(*) FROM temp.vog_expected_roles)
    AND NOT EXISTS (SELECT id, menu_code, parent_id, path FROM temp.vog_ready_menu WHERE id NOT IN (500, 600)
               EXCEPT SELECT id, menu_code, parent_id, path FROM tb_menu)
    AND NOT EXISTS (SELECT 1 FROM tb_menu WHERE id = 600);
INSERT OR ROLLBACK INTO temp.vog_menu_guard
SELECT 0 WHERE NOT EXISTS (SELECT 1 FROM temp.vog_menu_guard WHERE conflict_key = 3);
RELEASE menu_110;
