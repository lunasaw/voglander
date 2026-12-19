-- Voglander 1.0.9 durable business-task core migration (SQLite)
-- 仅在停写、备份并验证恢复后执行。须在外层事务内执行，命令行使用 sqlite3 -bail，失败即回滚。
-- 直接执行前不得留有旧导出表（含空表）。备份后由 SqliteBusinessTaskSchemaMigrator 核对并按授权移除。
-- 连接私有计划表。id 为全量库目标，source_id 为应有的旧记录，NULL 只允许整组缺失。
CREATE TEMPORARY TABLE IF NOT EXISTS temp.vog_menu_plan (
    id BIGINT PRIMARY KEY, parent_id BIGINT, menu_code VARCHAR(64), menu_name VARCHAR(255), menu_type INTEGER,
    path VARCHAR(255), component VARCHAR(255), icon VARCHAR(255), sort_order INTEGER, status INTEGER,
    permission VARCHAR(255), meta VARCHAR(512), source_id BIGINT, source_parent BIGINT, source_path VARCHAR(255)
);
-- 冲突才重复写入 0，由唯一键中止执行，避免依赖可关闭的 CHECK。
CREATE TEMPORARY TABLE IF NOT EXISTS temp.vog_menu_guard (conflict_key INTEGER UNIQUE);
DELETE FROM temp.vog_menu_plan;
DELETE FROM temp.vog_menu_guard;
INSERT INTO temp.vog_menu_guard VALUES (0);
SAVEPOINT task_109;
-- 此步只校验设备和级联菜单的归属，保留原级联层级。
INSERT INTO temp.vog_menu_plan (id, parent_id, menu_code, menu_type, path, component, permission)
VALUES
(500, 0, 'Device', 1, '/device', '', ''),
(600, 0, 'Cascade', 1, '/cascade', '', ''),
(601, 500, 'CascadePlatform', 2, '/device/cascade/platform', '/cascade/platform/list', 'Cascade:Platform:List'),
(602, 500, 'CascadeChannel', 2, '/device/cascade/channel', '/cascade/channel/list', 'Cascade:Channel:List'),
(60101, 601, 'CascadePlatformCreate', 3, NULL, NULL, 'Cascade:Platform:Create'),
(60102, 601, 'CascadePlatformEdit', 3, NULL, NULL, 'Cascade:Platform:Edit'),
(60103, 601, 'CascadePlatformDelete', 3, NULL, NULL, 'Cascade:Platform:Delete'),
(60104, 601, 'CascadePlatformStatus', 3, NULL, NULL, 'Cascade:Platform:Status'),
(60201, 602, 'CascadeChannelCreate', 3, NULL, NULL, 'Cascade:Channel:Create'),
(60202, 602, 'CascadeChannelEdit', 3, NULL, NULL, 'Cascade:Channel:Edit'),
(60203, 602, 'CascadeChannelDelete', 3, NULL, NULL, 'Cascade:Channel:Delete');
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
-- 1.0.8 也有尚未播种的权限表。此步不创建或分配设备目录。
UPDATE temp.vog_menu_plan SET source_id = NULL WHERE id IN (500, 601, 602, 60101, 60102, 60103, 60104, 60201, 60202, 60203)
    AND NOT EXISTS (SELECT 1 FROM tb_menu WHERE menu_code IN ('Cascade', 'CascadePlatform'))
    AND (id <> 500 OR NOT EXISTS (SELECT 1 FROM tb_menu WHERE id = 500));
UPDATE temp.vog_menu_plan SET source_id = NULL WHERE id IN (800, 801, 80101, 80102)
    AND NOT EXISTS (SELECT 1 FROM tb_menu WHERE menu_code = 'TaskManagement');
UPDATE temp.vog_menu_plan SET source_parent = 600, source_path = substr(path, 8)
WHERE id IN (601, 602) AND EXISTS (SELECT 1 FROM tb_menu WHERE id = 600 AND menu_code = 'Cascade');
UPDATE temp.vog_menu_plan SET source_id = CASE id WHEN 800 THEN 600 WHEN 801 THEN 601 WHEN 80101 THEN 60101 ELSE 60102 END,
    source_parent = CASE parent_id WHEN 800 THEN 600 WHEN 801 THEN 601 ELSE 0 END
WHERE id IN (800, 801, 80101, 80102) AND EXISTS (SELECT 1 FROM tb_menu WHERE id = 600 AND menu_code = 'TaskManagement');

-- 预检时解析所有目标列，双向核对菜单归属、父子关系及孤立授权，整份计划通过才写入 1。
INSERT INTO temp.vog_menu_guard
SELECT CASE WHEN count(*) = 15 THEN 1 ELSE 0 END FROM temp.vog_menu_plan
UNION ALL
SELECT 0 FROM main.sqlite_master WHERE name = 'tb_export_task' COLLATE NOCASE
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
    OR (p.id IN (800, 801, 80101, 80102) AND p.source_id IS NULL AND m.menu_name = p.menu_name)
UNION ALL
SELECT 0 FROM (SELECT role_id, menu_id FROM tb_role_menu) r LEFT JOIN tb_menu m ON r.menu_id = m.id
WHERE m.id IS NULL AND r.menu_id IN (500, 600, 601, 602, 60101, 60102, 60103, 60104, 60201, 60202, 60203, 800, 801, 80101, 80102)
UNION ALL
SELECT 0 FROM tb_menu c JOIN tb_menu d ON d.id = 500
WHERE c.menu_code = 'Cascade' AND c.status <> d.status;

CREATE TABLE IF NOT EXISTS tb_biz_task (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    create_time DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
    update_time DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
    task_id VARCHAR(64) NOT NULL,
    task_type VARCHAR(64) NOT NULL,
    task_name VARCHAR(255) NOT NULL,
    description VARCHAR(512),
    task_mode VARCHAR(32) NOT NULL,
    schedule_start_time DATETIME,
    schedule_end_time DATETIME,
    interval_seconds INTEGER,
    next_plan_time DATETIME,
    schedule_version INTEGER NOT NULL DEFAULT 1,
    state VARCHAR(32) NOT NULL,
    priority INTEGER NOT NULL DEFAULT 0,
    last_execution_id VARCHAR(64),
    last_execute_time DATETIME,
    completed_time DATETIME,
    planned_count INTEGER NOT NULL DEFAULT 0,
    success_count INTEGER NOT NULL DEFAULT 0,
    failed_count INTEGER NOT NULL DEFAULT 0,
    missed_count INTEGER NOT NULL DEFAULT 0,
    cancelled_count INTEGER NOT NULL DEFAULT 0,
    progress_current INTEGER NOT NULL DEFAULT 0,
    progress_total INTEGER NOT NULL DEFAULT 0,
    progress_message VARCHAR(512),
    progress_revision INTEGER NOT NULL DEFAULT 0,
    biz_key VARCHAR(128),
    subject_type VARCHAR(64),
    subject_id VARCHAR(128),
    payload TEXT NOT NULL,
    payload_version INTEGER NOT NULL,
    result_ref_type VARCHAR(64),
    result_ref_id VARCHAR(128),
    result_summary TEXT,
    last_failure_code VARCHAR(64),
    last_failure_message VARCHAR(512),
    origin_task_id VARCHAR(64),
    origin_execution_id VARCHAR(64),
    owner_type VARCHAR(32) NOT NULL,
    owner_id VARCHAR(64) NOT NULL,
    organization_id VARCHAR(64),
    idempotency_key VARCHAR(128),
    version INTEGER NOT NULL DEFAULT 0
);
CREATE UNIQUE INDEX IF NOT EXISTS uk_biz_task_task_id ON tb_biz_task(task_id);
CREATE UNIQUE INDEX IF NOT EXISTS uk_biz_task_idempotency ON tb_biz_task(owner_type,owner_id,task_type,idempotency_key);
CREATE INDEX IF NOT EXISTS idx_biz_task_due ON tb_biz_task(state,next_plan_time);
CREATE INDEX IF NOT EXISTS idx_biz_task_type_state ON tb_biz_task(task_type,state,create_time);
CREATE INDEX IF NOT EXISTS idx_biz_task_owner ON tb_biz_task(owner_type,owner_id,create_time);
CREATE INDEX IF NOT EXISTS idx_biz_task_biz_key ON tb_biz_task(biz_key,task_type);
CREATE INDEX IF NOT EXISTS idx_biz_task_subject ON tb_biz_task(subject_type,subject_id,create_time);

CREATE TABLE IF NOT EXISTS tb_biz_task_execution (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    create_time DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
    update_time DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
    execution_id VARCHAR(64) NOT NULL,
    task_id VARCHAR(64) NOT NULL,
    schedule_version INTEGER NOT NULL DEFAULT 1,
    planned_at DATETIME NOT NULL,
    deadline_at DATETIME,
    state VARCHAR(32) NOT NULL,
    attempt_count INTEGER NOT NULL DEFAULT 0,
    max_attempts INTEGER NOT NULL DEFAULT 1,
    next_attempt_time DATETIME,
    started_at DATETIME,
    heartbeat_at DATETIME,
    finished_at DATETIME,
    claim_token VARCHAR(128),
    worker_node VARCHAR(128),
    lease_until DATETIME,
    progress_current INTEGER NOT NULL DEFAULT 0,
    progress_total INTEGER NOT NULL DEFAULT 0,
    progress_message VARCHAR(512),
    progress_revision INTEGER NOT NULL DEFAULT 0,
    result_ref_type VARCHAR(64),
    result_ref_id VARCHAR(128),
    result_summary TEXT,
    failure_code VARCHAR(64),
    failure_message VARCHAR(512),
    retryable INTEGER NOT NULL DEFAULT 0,
    retry_origin_execution_id VARCHAR(64),
    version INTEGER NOT NULL DEFAULT 0
);
CREATE UNIQUE INDEX IF NOT EXISTS uk_biz_task_execution_id ON tb_biz_task_execution(execution_id);
CREATE UNIQUE INDEX IF NOT EXISTS uk_biz_task_execution_plan ON tb_biz_task_execution(task_id,schedule_version,planned_at);
CREATE INDEX IF NOT EXISTS idx_biz_task_execution_task ON tb_biz_task_execution(task_id,planned_at);
CREATE INDEX IF NOT EXISTS idx_biz_task_execution_pending ON tb_biz_task_execution(state,next_attempt_time);
CREATE INDEX IF NOT EXISTS idx_biz_task_execution_lease ON tb_biz_task_execution(state,lease_until);
CREATE INDEX IF NOT EXISTS idx_biz_task_execution_retry_origin ON tb_biz_task_execution(retry_origin_execution_id);

CREATE TABLE IF NOT EXISTS tb_biz_task_event (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    create_time DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
    event_id VARCHAR(64) NOT NULL,
    task_id VARCHAR(64) NOT NULL,
    execution_id VARCHAR(64),
    event_type VARCHAR(64) NOT NULL,
    from_state VARCHAR(32),
    to_state VARCHAR(32),
    attempt_no INTEGER,
    progress_current INTEGER,
    progress_total INTEGER,
    progress_message VARCHAR(512),
    failure_code VARCHAR(64),
    failure_message VARCHAR(512),
    actor_type VARCHAR(32),
    actor_id VARCHAR(64),
    worker_node VARCHAR(128),
    trace_id VARCHAR(128),
    dedupe_key VARCHAR(128),
    event_data TEXT,
    occurred_at DATETIME NOT NULL
);
CREATE UNIQUE INDEX IF NOT EXISTS uk_biz_task_event_id ON tb_biz_task_event(event_id);
CREATE UNIQUE INDEX IF NOT EXISTS uk_biz_task_event_dedupe ON tb_biz_task_event(task_id,dedupe_key);
CREATE INDEX IF NOT EXISTS idx_biz_task_event_task ON tb_biz_task_event(task_id,occurred_at);
CREATE INDEX IF NOT EXISTS idx_biz_task_event_execution ON tb_biz_task_event(execution_id,occurred_at);
CREATE INDEX IF NOT EXISTS idx_biz_task_event_type ON tb_biz_task_event(event_type,occurred_at);

CREATE TEMP TABLE IF NOT EXISTS temp.vog_expected_roles (role_id INTEGER, menu_id INTEGER);
DELETE FROM temp.vog_expected_roles;
INSERT INTO temp.vog_expected_roles (role_id, menu_id)
SELECT r.role_id, p.id AS menu_id
FROM tb_role_menu r JOIN temp.vog_menu_plan p ON r.menu_id = p.source_id
UNION SELECT 1, id FROM temp.vog_menu_plan WHERE id IN (800, 801, 80101, 80102) AND source_id IS NULL;

-- 所有菜单及授权变更只读取有效计划。缺少临时表或未通过预检时，视图无法供数。
CREATE TEMP VIEW IF NOT EXISTS temp.vog_ready_menu AS
SELECT p.* FROM temp.vog_menu_plan p JOIN temp.vog_menu_guard g ON g.conflict_key = 1
    CROSS JOIN (SELECT count(*) FROM temp.vog_expected_roles);
-- 只移动经校验的四条旧任务记录及对应授权，保留原有状态、自定义字段和撤权。
UPDATE tb_role_menu SET menu_id = p.id FROM temp.vog_ready_menu p
WHERE menu_id = p.source_id AND p.source_id <> p.id;
UPDATE tb_menu SET id = p.id, parent_id = p.parent_id FROM temp.vog_ready_menu p
WHERE tb_menu.id = p.source_id AND p.source_id <> p.id;

-- 只为首次安装的整组写入种子与管理员关系，重跑不补回已撤销的授权。
INSERT INTO tb_menu (id, parent_id, menu_code, menu_name, menu_type, path, component, icon, sort_order,
                     status, permission, meta)
SELECT id, parent_id, menu_code, menu_name, menu_type, path, component, icon, sort_order, status, permission, meta
FROM temp.vog_ready_menu WHERE id IN (800, 801, 80101, 80102) AND source_id IS NULL;
INSERT INTO tb_role_menu (role_id, menu_id)
SELECT 1, id FROM temp.vog_ready_menu WHERE id IN (800, 801, 80101, 80102) AND source_id IS NULL;

-- 缺少临时标记时以固有 rowid 冲突回滚 DDL。正常路径也撤销零行 INSERT 对自增序号的初始化。
SAVEPOINT guard_ddl;
INSERT OR ROLLBACK INTO main.tb_biz_task (rowid)
SELECT 0 FROM (VALUES (0), (0))
WHERE NOT EXISTS (SELECT 1 FROM temp.sqlite_master WHERE type = 'table' AND name = 'vog_menu_guard')
    AND NOT EXISTS (SELECT 1 FROM pragma_table_xinfo('tb_biz_task') WHERE name = 'rowid' COLLATE NOCASE);
ROLLBACK TO guard_ddl;
RELEASE guard_ddl;
-- 全部核验通过才写入 2。即使业务表缺失或字段解析失败，最终回滚也只依赖临时标记。
INSERT INTO temp.vog_menu_guard
SELECT 2 WHERE EXISTS (SELECT 1 FROM temp.vog_ready_menu)
    AND (SELECT count(*) FROM sqlite_master WHERE type = 'index'
        AND tbl_name IN ('tb_biz_task', 'tb_biz_task_execution', 'tb_biz_task_event') AND name IN (
        'uk_biz_task_task_id', 'uk_biz_task_idempotency', 'idx_biz_task_due', 'idx_biz_task_type_state',
        'idx_biz_task_owner', 'idx_biz_task_biz_key', 'idx_biz_task_subject', 'uk_biz_task_execution_id',
        'uk_biz_task_execution_plan', 'idx_biz_task_execution_task', 'idx_biz_task_execution_pending',
        'idx_biz_task_execution_lease', 'idx_biz_task_execution_retry_origin', 'uk_biz_task_event_id',
        'uk_biz_task_event_dedupe', 'idx_biz_task_event_task', 'idx_biz_task_event_execution', 'idx_biz_task_event_type')) = 18
    -- 原授权不得缺失，也不能额外增加同组授权。
    AND NOT EXISTS (SELECT role_id, menu_id FROM temp.vog_expected_roles EXCEPT SELECT role_id, menu_id FROM tb_role_menu)
    AND (SELECT count(*) FROM tb_role_menu WHERE menu_id IN (SELECT id FROM temp.vog_ready_menu))
        = (SELECT count(*) FROM temp.vog_expected_roles)
    AND NOT EXISTS (SELECT id, menu_code, parent_id, path FROM temp.vog_ready_menu WHERE id IN (800, 801, 80101, 80102)
               EXCEPT SELECT id, menu_code, parent_id, path FROM tb_menu);
INSERT OR ROLLBACK INTO temp.vog_menu_guard
SELECT 0 WHERE NOT EXISTS (SELECT 1 FROM temp.vog_menu_guard WHERE conflict_key = 2);
RELEASE task_109;

-- 外层事务失败时也会回滚临时表。若调用方仍继续读，仅重建本连接的阻断标记，禁止接着应用 1.0.10。
CREATE TEMPORARY TABLE IF NOT EXISTS temp.vog_menu_guard (conflict_key INTEGER UNIQUE);
INSERT INTO temp.vog_menu_guard SELECT -1
WHERE NOT EXISTS (SELECT 1 FROM temp.vog_menu_guard WHERE conflict_key IN (-1, 2));
DELETE FROM temp.vog_menu_guard WHERE conflict_key > 0;
