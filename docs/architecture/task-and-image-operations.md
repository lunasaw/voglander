# 长任务与图像采集运维

[架构总览](overview.md#业务长任务内核分层) · [长任务引擎设计](../../openspec/changes/add-durable-business-task-engine/design.md) · [图像资产与采集设计](../../openspec/changes/add-image-asset-collection/design.md)

## 升级前核对旧导出任务

从使用 `tb_export_task` 的版本升级时，先停旧写入和任务调度，对目标库做原生备份并验证可恢复性。若旧表存在，用 `SELECT COUNT(*) FROM tb_export_task` 清点记录，保留执行时间、目标环境、备份标识和行数。**旧表非空立即停止，本次升级不授权清空、转换或删除旧记录。**

- SQLite 可使用[旧导出表预检脚本](../../scripts/preflight-legacy-export-task.sh)备份并清点。旧表检查还会在 [SQLite 长任务迁移器](../../voglander-repository/src/main/java/io/github/lunasaw/voglander/repository/config/SqliteBusinessTaskSchemaMigrator.java)中执行。
- MySQL 和 PostgreSQL 分别在对应实例上备份和核对。旧表清理与长任务建表分开处理。
- 新导出功能按 `DATA_EXPORT` 类型接入 `LongTaskHandler`。导出文件等领域数据由完成事务写入业务明细，任务表记录调度、执行、结果引用和审计。保留新旧标识的边界，避免复用旧表数字 ID 和已移除的 `/api/v1/exportTask/*` 接口。

## 管理员设备清单导出

按 [1.0.40 迁移与回退](../../sql/migration/1.0.40-DEVICE-EXPORT.md)接入。新增路由常驻，功能默认关闭，不复用旧导出路由。只有启用的站点管理员 1 且当前有效角色绑定启用的 `Device:Device:Query` 才可提交或下载。仅接受 `Authorization: Bearer`，不接受查询串令牌。提交、执行各批次、完成和下载都复核授权。查询任务中心同时要求 `Task:Query`，权限读取失败时仅隐藏新主体。

| 配置 | 默认值 | 适用范围 |
| --- | --- | --- |
| `voglander.device-export.enabled` | `false` | 仅此功能。提交还要求 `voglander.task.enabled=true` 与 `voglander.task.runtime-enabled=true` 同时生效 |
| `voglander.device-export.max-rows` | 100000 | 1 至 100000 条设备，不含表头 |
| `voglander.device-export.max-bytes` | 8388608 | 27 至 8388608 字节，含表头、转义和换行 |
| `voglander.device-export.retention-hours` | 24 | 1 至 24 小时，自本次暂存起计算，调整不延长旧文件有效期 |

在同版节点统一配置并预留每个并发工作线程的缓冲内存及数据库空间。超过任一上限即失败，不返回部分数据。任务执行器关闭时禁止提交。其他任务的运行开关和旧配置组合保持原行为。

1. `POST /api/v1/device-exports` 不带正文和查询参数。`Idempotency-Key` 必填，1–128 个可见 ASCII 字符，不含空格。成功的 `AjaxResult.data` 仅含 `taskId`。同键同请求回读原任务，包括过期或失败的任务。需要重新生成时使用新键。复用键对应不同请求返回 409/600007，非法参数 400/600001。
2. `GET /api/v1/business-tasks/{taskId}` 回读状态。仅 `DATA_EXPORT` 和 `DEVICE_CSV` 组合启用专用处理器，`ONCE` 执行，能力仅进度。瞬时存储故障或失租最多执行两次。通用暂停、恢复、取消、手工重试均不能触发导出。新主体不向通用 SSE 广播，旧任务及其能力清单不变。
3. `GET /api/v1/device-exports/{taskId}/file` 下载本人完成的当前文件。成功返回 `text/csv;charset=UTF-8`、固定附件名 `devices.csv` 和 `Cache-Control: no-store`。无关任务、无文件、失败或过期返回 404/720000，处理中 409/720003。两入口未登录为 401/401，已登录无权限 403/720006，功能停用或存储故障 503/720012。

每次执行开始记录 `tb_device.id` 上界，按主键升序每批最多 500 行。只投影游标和四列 `deviceId,name,type,status`。不读 IP、端口、凭据、连接地址、扩展配置等字段。各批以读取时的已提交值为准，后续高于上界的新增不纳入，未读取的更新和删除可能反映在后续批次中。UTF-8、CRLF 行尾，空值为空字段，文本用双引号包围，内嵌引号双写。首字符为制表或换行，或跳过空白及格式字符后以 `= + - @` 开头时前置单引号。拒绝其他控制字符。

`STAGED` 文件不可取件。完成事务共同提交本代 `READY`、任务与执行成功状态及事件。回滚时补偿只清理本代暂存。到期即禁下载，独立维护任务每小时最多回收 100 份到期结果，排除当前运行或被成功引用的暂存。高负载下监测到期积压和存储余量。任务摘要只含行数，不把内容写入通用任务、日志或 SSE。结果表和备份按设备数据限制访问。

## 核对表结构与运行开关

先核对目标版本已执行的迁移。旧库首次引入这两组能力时，先准备长任务表并验证，再准备图像资产、来源和采集配置表。以下是初次引入时的基线脚本，后续版本还需核对[区划与绑定](../image-collection-regions.md)及[区域调度](image-collection-region-rules.md)的增量要求。

| 数据库 | 任务引擎 | 图像采集 |
| --- | --- | --- |
| SQLite | [建表](../../sql/migration/sqlite/1.0.9-durable-business-task-engine.sql) · [验证](../../sql/migration/sqlite/1.0.9-durable-business-task-engine-validation.sql) | [图像表](../../sql/migration/sqlite/1.0.9-image-asset-collection.sql) |
| MySQL | [建表](../../sql/migration/mysql/1.0.9-durable-business-task-engine.sql) · [验证](../../sql/migration/mysql/1.0.9-durable-business-task-engine-validation.sql) | [图像表](../../sql/migration/mysql/1.0.9-image-asset-collection.sql) |
| PostgreSQL | [建表](../../sql/migration/postgresql/1.0.9-durable-business-task-engine.sql) · [验证](../../sql/migration/postgresql/1.0.9-durable-business-task-engine-validation.sql) | [图像表](../../sql/migration/postgresql/1.0.9-image-asset-collection.sql) |

核对 `voglander.image.enabled`、`voglander.task.runtime-enabled` 和 `IMAGE_COLLECTION` 处理器的注册状态。区域规则另有调度开关。排查“规则已保存但未产图”时，依次检查调度、权限、区划绑定、设备与通道在线状态、取流租约和存储写入。

## 长任务恢复与竞争排查

用有权查询该任务的身份读取 `GET /api/v1/business-tasks/{taskId}` 和 `GET /api/v1/business-task-executions/{executionId}`。按执行编号关联父任务、尝试次数和事件顺序。自动重试沿用执行编号，重新领取后 `attemptCount` 增加。不要因为一次请求超时就重复提交。

| 观察结果 | 判断和下一步 |
| --- | --- |
| `PENDING` 或 `RETRY_WAIT` 长时间不变 | 核对 `voglander.task.enabled`、`voglander.task.runtime-enabled`、父任务状态和 `nextAttemptTime`。查看 `voglander.business.queue.depth` 与执行器拒绝日志。队满会结束当前批次的投递，未领取项等待后续扫描。 |
| 执行失租后回到 `RETRY_WAIT` | 对照 `LEASE_EXPIRED`、剩余尝试次数、重试时间与截止时间。可重试时父任务不累计失败。观察 `voglander.business.lease.recovery` 和随后的执行详情，确认只增加了一次领取。 |
| 旧实例迟到、结果写入回滚 | 核对当前尝试、结果引用和成功事件。已成功的一次性任务应只有一条已提交的成功事件，执行为 `SUCCEEDED`，父任务为 `COMPLETED`。如补偿失败，按领域对账规则单独核实旧尝试的产物归属。不要清除当前结果或手改任务状态。 |

新处理器须按任务类型和载荷版本注册，耗时步骤应校验心跳结果。把领域提交放入完成事务，给事务外部的临时产物设置按尝试隔离、可重复调用的补偿。可参考[竞争和恢复契约](../../voglander-web/src/test/java/io/github/lunasaw/voglander/service/task/TaskReplayContractTest.java)。该测试使用固定时钟、可控处理器和模拟存储，复建调度组件以验证恢复逻辑。实际进程重启、跨库事务和跨实例运行仍需单独验收。

## 定位采集与存储故障

| 现象 | 检查入口 |
| --- | --- |
| 任务失败或反复重试 | 在[采集处理器](../../voglander-service/src/main/java/io/github/lunasaw/voglander/service/image/ImageCollectionTaskHandler.java)区分权限与配置错误、取流失败、截图超时和存储错误。结合 `image_collection_handler_total` 与 `image_snapshot_duration_seconds` 定位失败阶段。 |
| 某些实例读不到图片 | 按[存储配置](../../voglander-integration/src/main/java/io/github/lunasaw/voglander/intergration/wrapper/image/config/ImageStorageConfiguration.java)核对存储提供方。本地存储使用 `voglander.image.storage.local-root`。多实例需要能访问相同的最终对象，临时文件按工作节点隔离。 |
| 有文件但无资产记录 | 对照[完成事务](../../voglander-service/src/main/java/io/github/lunasaw/voglander/service/image/ImageCollectionCompletionParticipant.java)与补偿记录，检查 `image_storage_orphan_total`。核清资产归属前保留永久对象的默认只报告模式。 |
| 有资产记录但文件缺失 | 检查共享卷或对象存储的可见性，并对照[存储核对服务](../../voglander-service/src/main/java/io/github/lunasaw/voglander/service/image/ImageStorageReconciliationService.java)中的缺失对象、未登记对象和临时文件统计。 |

## 普通图片的永久存储对账

默认保留 `voglander.image.storage.reconciliation-report-only=true`。对账按主键分批核对所有登记，任何状态的记录都保护同键对象。临时文件仍按原有暂存期限单独清扫。`image_storage_reconciliation_total` 是累计计数。比较相邻完整轮次的增量，`UNREGISTERED` 计当轮未登记的对象，`MISSING` 只计当前存储范围内确认缺失的 `AVAILABLE` 对象。永久对象清理发生在报告之后，成功时下一轮才会反映减少。

显式设为 `false` 时，只有本实例收到 MinIO 原生版本号、上传幂等竞争已明确落败且补偿失败的对象才可能清理。上轮和本轮完整报告要指向同一版本，最后写入时间须严格超过 24 小时。清理前复查该键只有目标版本且无删除标记，按存储键和资产编号重新检查登记，随后只删除指定版本。

LOCAL、不支持版本删除的存储、历史多版本、来源或事务结果不明、仍在写入和重启后失去写入凭据的对象都只报告。每个实例最多保留 1024 个失败写入凭据，超限淘汰后保留对应对象。扫描失败会中断连续报告资格。需要停止永久对象清理时先恢复默认值，再回退程序。已删除的原件只能从可信备份恢复。

## 回滚

先停止新任务和图像采集，核对执行中的租约、任务和临时对象，再切回兼容版本。保留图像表、迁移记录和已存储的文件。若旧应用依赖已经移除的 `tb_export_task`，需要恢复升级前的对应备份，重建空表无法恢复原数据。
