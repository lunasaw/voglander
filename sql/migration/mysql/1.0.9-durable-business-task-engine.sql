-- Voglander 1.0.9 durable business-task core migration (MySQL 8)
-- 仅在停写、备份并验证恢复后执行。使用 mysql 批处理，严禁 --force，失败后断开并按备份恢复已提交的 DDL。
-- 连接私有计划表。id 为全量库目标，source_id 为应有的旧记录，NULL 只允许整组缺失。
CREATE TEMPORARY TABLE IF NOT EXISTS vog_menu_plan (
    id BIGINT PRIMARY KEY, parent_id BIGINT, menu_code VARCHAR(64), menu_name VARCHAR(255), menu_type INTEGER,
    path VARCHAR(255), component VARCHAR(255), icon VARCHAR(255), sort_order INTEGER, status INTEGER,
    permission VARCHAR(255), meta VARCHAR(512), source_id BIGINT, source_parent BIGINT, source_path VARCHAR(255)
);
-- 冲突才重复写入 0，由唯一键中止执行，避免依赖可关闭的 CHECK。
CREATE TEMPORARY TABLE IF NOT EXISTS vog_menu_guard (conflict_key INTEGER UNIQUE);
DELETE FROM vog_menu_plan;
DELETE FROM vog_menu_guard;
INSERT INTO vog_menu_guard VALUES (0);
-- 此步只校验设备和级联菜单的归属，保留原级联层级。
INSERT INTO vog_menu_plan (id, parent_id, menu_code, menu_type, path, component, permission)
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
INSERT INTO vog_menu_plan (id, parent_id, menu_code, menu_name, menu_type, path, component, icon, sort_order,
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

UPDATE vog_menu_plan SET source_id = id, source_parent = parent_id, source_path = path;
-- 1.0.8 也有尚未播种的权限表。此步不创建或分配设备目录。
UPDATE vog_menu_plan SET source_id = NULL WHERE id = 500
    AND NOT EXISTS (SELECT 1 FROM tb_menu WHERE id = 500 OR menu_code IN ('Cascade', 'CascadePlatform'));
UPDATE vog_menu_plan SET source_id = NULL WHERE id = 600
    AND NOT EXISTS (SELECT 1 FROM tb_menu WHERE menu_code = 'Cascade');
UPDATE vog_menu_plan SET source_id = NULL WHERE id IN (601, 602, 60101, 60102, 60103, 60104, 60201, 60202, 60203)
    AND NOT EXISTS (SELECT 1 FROM tb_menu WHERE menu_code IN ('Cascade', 'CascadePlatform'));
UPDATE vog_menu_plan SET source_id = NULL WHERE id IN (800, 801, 80101, 80102)
    AND NOT EXISTS (SELECT 1 FROM tb_menu WHERE menu_code = 'TaskManagement');
UPDATE vog_menu_plan SET source_parent = 600,
    source_path = CASE id WHEN 601 THEN '/cascade/platform' ELSE '/cascade/channel' END
WHERE id IN (601, 602) AND EXISTS (SELECT 1 FROM tb_menu WHERE id = 600 AND menu_code = 'Cascade');
UPDATE vog_menu_plan SET source_id = CASE id WHEN 800 THEN 600 WHEN 801 THEN 601 WHEN 80101 THEN 60101 ELSE 60102 END,
    source_parent = CASE parent_id WHEN 800 THEN 600 WHEN 801 THEN 601 ELSE 0 END
WHERE id IN (800, 801, 80101, 80102) AND EXISTS (SELECT 1 FROM tb_menu WHERE id = 600 AND menu_code = 'TaskManagement');

-- 双向核对编号、编码及父子关系。未知子项、残缺组、混合权限、孤立授权均先报错，不能猜测归属。
INSERT INTO vog_menu_guard
SELECT CASE WHEN m.id = p.source_id AND m.parent_id = p.source_parent AND m.menu_type = p.menu_type
    AND m.status IN (0, 1)
    AND CAST(m.menu_code AS BINARY(255)) = CAST(p.menu_code AS BINARY(255))
    AND CAST(m.permission AS BINARY(255)) = CAST(p.permission AS BINARY(255))
    AND (CAST(m.path AS BINARY(255)) = CAST(p.source_path AS BINARY(255)) OR (m.path IS NULL AND p.source_path IS NULL))
    AND (CAST(m.component AS BINARY(255)) = CAST(p.component AS BINARY(255)) OR (m.component IS NULL AND p.component IS NULL)) THEN NULL ELSE 0 END
FROM tb_menu m LEFT JOIN vog_menu_plan p ON LOWER(TRIM(m.menu_code)) = LOWER(p.menu_code)
WHERE p.id IS NOT NULL OR m.id IN (500, 600, 601, 602, 60101, 60102, 60103, 60104, 60201, 60202, 60203, 800, 801, 80101, 80102)
    OR m.parent_id IN (600, 601, 602, 60101, 60102, 60103, 60104, 60201, 60202, 60203, 800, 801, 80101, 80102);
INSERT INTO vog_menu_guard
SELECT 0 FROM vog_menu_plan p LEFT JOIN tb_menu m ON m.id = p.source_id AND m.menu_code = p.menu_code
WHERE p.source_id IS NOT NULL AND m.id IS NULL;
-- 与 MenuManager.isMenuPathExists 一致，按路径列原有规则比较，排除已确认的同一菜单源行。
INSERT INTO vog_menu_guard
SELECT 0 FROM tb_menu m JOIN vog_menu_plan p ON m.path = p.path
WHERE p.id IN (601, 602, 800, 801) AND p.path <> ''
    AND (p.source_id IS NULL OR m.id <> p.source_id);
INSERT INTO vog_menu_guard
SELECT 0 FROM tb_role_menu r LEFT JOIN tb_menu m ON r.menu_id = m.id
WHERE m.id IS NULL AND r.menu_id IN (500, 600, 601, 602, 60101, 60102, 60103, 60104, 60201, 60202, 60203, 800, 801, 80101, 80102);
INSERT INTO vog_menu_guard
SELECT 0 FROM tb_menu c JOIN tb_menu d ON d.id = 500
WHERE c.menu_code = 'Cascade' AND c.status <> d.status;

-- 旧导出表必须先备份、清点。非空时另行授权处理，此脚本只能移除空表。
-- 静态 SQL 缺表时仅建立计数占位并立即移除。回退旧程序必须恢复完整备份。
CREATE TABLE IF NOT EXISTS tb_export_task (preflight_only INTEGER NOT NULL);
INSERT INTO vog_menu_guard SELECT CASE WHEN COUNT(*) = 0 THEN NULL ELSE 0 END FROM tb_export_task;
DROP TABLE IF EXISTS `tb_export_task`;

CREATE TABLE IF NOT EXISTS `tb_biz_task`
(
    `id`                   bigint unsigned NOT NULL AUTO_INCREMENT,
    `create_time`          datetime        NOT NULL DEFAULT CURRENT_TIMESTAMP,
    `update_time`          datetime        NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    `task_id`              varchar(64)     NOT NULL,
    `task_type`            varchar(64)     NOT NULL,
    `task_name`            varchar(255)    NOT NULL,
    `description`          varchar(512)             DEFAULT NULL,
    `task_mode`            varchar(32)     NOT NULL,
    `schedule_start_time`  datetime                 DEFAULT NULL,
    `schedule_end_time`    datetime                 DEFAULT NULL,
    `interval_seconds`     bigint                   DEFAULT NULL,
    `next_plan_time`       datetime                 DEFAULT NULL,
    `schedule_version`     int             NOT NULL DEFAULT 1,
    `state`                varchar(32)     NOT NULL,
    `priority`             int             NOT NULL DEFAULT 0,
    `last_execution_id`    varchar(64)              DEFAULT NULL,
    `last_execute_time`    datetime                 DEFAULT NULL,
    `completed_time`       datetime                 DEFAULT NULL,
    `planned_count`        int             NOT NULL DEFAULT 0,
    `success_count`        int             NOT NULL DEFAULT 0,
    `failed_count`         int             NOT NULL DEFAULT 0,
    `missed_count`         int             NOT NULL DEFAULT 0,
    `cancelled_count`      int             NOT NULL DEFAULT 0,
    `progress_current`     bigint          NOT NULL DEFAULT 0,
    `progress_total`       bigint          NOT NULL DEFAULT 0,
    `progress_message`     varchar(512)             DEFAULT NULL,
    `progress_revision`    bigint          NOT NULL DEFAULT 0,
    `biz_key`              varchar(128)             DEFAULT NULL,
    `subject_type`         varchar(64)              DEFAULT NULL,
    `subject_id`           varchar(128)             DEFAULT NULL,
    `payload`              text            NOT NULL,
    `payload_version`      int             NOT NULL,
    `result_ref_type`      varchar(64)              DEFAULT NULL,
    `result_ref_id`        varchar(128)             DEFAULT NULL,
    `result_summary`       text,
    `last_failure_code`    varchar(64)              DEFAULT NULL,
    `last_failure_message` varchar(512)             DEFAULT NULL,
    `origin_task_id`       varchar(64)              DEFAULT NULL,
    `origin_execution_id`  varchar(64)              DEFAULT NULL,
    `owner_type`           varchar(32)     NOT NULL,
    `owner_id`             varchar(64)     NOT NULL,
    `organization_id`      varchar(64)              DEFAULT NULL,
    `idempotency_key`      varchar(128)             DEFAULT NULL,
    `version`              int             NOT NULL DEFAULT 0,
    PRIMARY KEY (`id`),
    UNIQUE KEY `uk_biz_task_task_id` (`task_id`),
    UNIQUE KEY `uk_biz_task_idempotency` (`owner_type`, `owner_id`, `task_type`, `idempotency_key`),
    KEY `idx_biz_task_due` (`state`, `next_plan_time`),
    KEY `idx_biz_task_type_state` (`task_type`, `state`, `create_time`),
    KEY `idx_biz_task_owner` (`owner_type`, `owner_id`, `create_time`),
    KEY `idx_biz_task_biz_key` (`biz_key`, `task_type`),
    KEY `idx_biz_task_subject` (`subject_type`, `subject_id`, `create_time`)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_bin COMMENT = '通用业务任务';

CREATE TABLE IF NOT EXISTS `tb_biz_task_execution`
(
    `id`                        bigint unsigned NOT NULL AUTO_INCREMENT,
    `create_time`               datetime        NOT NULL DEFAULT CURRENT_TIMESTAMP,
    `update_time`               datetime        NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    `execution_id`              varchar(64)     NOT NULL,
    `task_id`                   varchar(64)     NOT NULL,
    `schedule_version`          int             NOT NULL DEFAULT 1,
    `planned_at`                datetime        NOT NULL,
    `deadline_at`               datetime                 DEFAULT NULL,
    `state`                     varchar(32)     NOT NULL,
    `attempt_count`             int             NOT NULL DEFAULT 0,
    `max_attempts`              int             NOT NULL DEFAULT 1,
    `next_attempt_time`         datetime                 DEFAULT NULL,
    `started_at`                datetime                 DEFAULT NULL,
    `heartbeat_at`              datetime                 DEFAULT NULL,
    `finished_at`               datetime                 DEFAULT NULL,
    `claim_token`               varchar(128)             DEFAULT NULL,
    `worker_node`               varchar(128)             DEFAULT NULL,
    `lease_until`               datetime                 DEFAULT NULL,
    `progress_current`          bigint          NOT NULL DEFAULT 0,
    `progress_total`            bigint          NOT NULL DEFAULT 0,
    `progress_message`          varchar(512)             DEFAULT NULL,
    `progress_revision`         bigint          NOT NULL DEFAULT 0,
    `result_ref_type`           varchar(64)              DEFAULT NULL,
    `result_ref_id`             varchar(128)             DEFAULT NULL,
    `result_summary`            text,
    `failure_code`              varchar(64)              DEFAULT NULL,
    `failure_message`           varchar(512)             DEFAULT NULL,
    `retryable`                 tinyint(1)      NOT NULL DEFAULT 0,
    `retry_origin_execution_id` varchar(64)              DEFAULT NULL,
    `version`                   int             NOT NULL DEFAULT 0,
    PRIMARY KEY (`id`),
    UNIQUE KEY `uk_biz_task_execution_id` (`execution_id`),
    UNIQUE KEY `uk_biz_task_execution_plan` (`task_id`, `schedule_version`, `planned_at`),
    KEY `idx_biz_task_execution_task` (`task_id`, `planned_at`),
    KEY `idx_biz_task_execution_pending` (`state`, `next_attempt_time`),
    KEY `idx_biz_task_execution_lease` (`state`, `lease_until`),
    KEY `idx_biz_task_execution_retry_origin` (`retry_origin_execution_id`)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_bin COMMENT = '通用业务任务执行';

CREATE TABLE IF NOT EXISTS `tb_biz_task_event`
(
    `id`               bigint unsigned NOT NULL AUTO_INCREMENT,
    `create_time`      datetime        NOT NULL DEFAULT CURRENT_TIMESTAMP,
    `event_id`         varchar(64)     NOT NULL,
    `task_id`          varchar(64)     NOT NULL,
    `execution_id`     varchar(64)              DEFAULT NULL,
    `event_type`       varchar(64)     NOT NULL,
    `from_state`       varchar(32)              DEFAULT NULL,
    `to_state`         varchar(32)              DEFAULT NULL,
    `attempt_no`       int                      DEFAULT NULL,
    `progress_current` bigint                   DEFAULT NULL,
    `progress_total`   bigint                   DEFAULT NULL,
    `progress_message` varchar(512)             DEFAULT NULL,
    `failure_code`     varchar(64)              DEFAULT NULL,
    `failure_message`  varchar(512)             DEFAULT NULL,
    `actor_type`       varchar(32)              DEFAULT NULL,
    `actor_id`         varchar(64)              DEFAULT NULL,
    `worker_node`      varchar(128)             DEFAULT NULL,
    `trace_id`         varchar(128)             DEFAULT NULL,
    `dedupe_key`       varchar(128)             DEFAULT NULL,
    `event_data`       text,
    `occurred_at`      datetime        NOT NULL,
    PRIMARY KEY (`id`),
    UNIQUE KEY `uk_biz_task_event_id` (`event_id`),
    UNIQUE KEY `uk_biz_task_event_dedupe` (`task_id`, `dedupe_key`),
    KEY `idx_biz_task_event_task` (`task_id`, `occurred_at`),
    KEY `idx_biz_task_event_execution` (`execution_id`, `occurred_at`),
    KEY `idx_biz_task_event_type` (`event_type`, `occurred_at`)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_bin COMMENT = '通用业务任务事件';

BEGIN;

-- 只移动经校验的四条旧任务记录及对应授权，保留原有状态、自定义字段和撤权。
UPDATE tb_role_menu
SET menu_id = CASE menu_id WHEN 600 THEN 800 WHEN 601 THEN 801 WHEN 60101 THEN 80101 WHEN 60102 THEN 80102 END
WHERE menu_id IN (SELECT source_id FROM vog_menu_plan WHERE source_id <> id);
UPDATE tb_menu
SET id = CASE id WHEN 600 THEN 800 WHEN 601 THEN 801 WHEN 60101 THEN 80101 WHEN 60102 THEN 80102 END,
    parent_id = CASE parent_id WHEN 600 THEN 800 WHEN 601 THEN 801 ELSE 0 END
WHERE id IN (SELECT source_id FROM vog_menu_plan WHERE source_id <> id);

-- 只为首次安装的整组写入种子与管理员关系，重跑不补回已撤销的授权。
INSERT INTO tb_menu (id, parent_id, menu_code, menu_name, menu_type, path, component, icon, sort_order,
                     status, permission, meta)
SELECT id, parent_id, menu_code, menu_name, menu_type, path, component, icon, sort_order, status, permission, meta
FROM vog_menu_plan WHERE id IN (800, 801, 80101, 80102) AND source_id IS NULL;
INSERT INTO tb_role_menu (role_id, menu_id)
SELECT 1, id FROM vog_menu_plan WHERE id IN (800, 801, 80101, 80102) AND source_id IS NULL;
COMMIT;
