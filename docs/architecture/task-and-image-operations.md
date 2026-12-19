# 长任务与图像采集运维

[架构总览](overview.md#业务长任务内核分层) · [长任务引擎设计](../../openspec/changes/add-durable-business-task-engine/design.md) · [图像资产与采集设计](../../openspec/changes/add-image-asset-collection/design.md)

## 升级前核对旧导出任务

从使用 `tb_export_task` 的版本升级时，先停旧写入和任务调度，对目标库做原生备份并验证可恢复性。若旧表存在，用 `SELECT COUNT(*) FROM tb_export_task` 清点记录，保留执行时间、目标环境、备份标识和行数。**旧表非空且没有明确的数据处置授权时，停止迁移。**

- SQLite 可使用[旧导出表预检脚本](../../scripts/preflight-legacy-export-task.sh)备份并清点。旧表检查还会在 [SQLite 长任务迁移器](../../voglander-repository/src/main/java/io/github/lunasaw/voglander/repository/config/SqliteBusinessTaskSchemaMigrator.java)中执行。
- MySQL 和 PostgreSQL 分别在对应实例上备份和核对。旧表清理与长任务建表分开处理。
- 新导出功能按 `DATA_EXPORT` 类型接入 `LongTaskHandler`。导出文件等领域数据由完成事务写入业务明细，任务表记录调度、执行、结果引用和审计。保留新旧标识的边界，避免复用旧表数字 ID 和已移除的 `/api/v1/exportTask/*` 接口。

## 核对表结构与运行开关

先核对目标版本已执行的迁移。旧库首次引入这两组能力时，先准备长任务表并验证，再准备图像资产、来源和采集配置表。以下是初次引入时的基线脚本，后续版本还需核对[区划与绑定](../image-collection-regions.md)及[区域调度](image-collection-region-rules.md)的增量要求。

| 数据库 | 任务引擎 | 图像采集 |
| --- | --- | --- |
| SQLite | [建表](../../sql/migration/sqlite/1.0.9-durable-business-task-engine.sql) · [验证](../../sql/migration/sqlite/1.0.9-durable-business-task-engine-validation.sql) | [图像表](../../sql/migration/sqlite/1.0.9-image-asset-collection.sql) |
| MySQL | [建表](../../sql/migration/mysql/1.0.9-durable-business-task-engine.sql) · [验证](../../sql/migration/mysql/1.0.9-durable-business-task-engine-validation.sql) | [图像表](../../sql/migration/mysql/1.0.9-image-asset-collection.sql) |
| PostgreSQL | [建表](../../sql/migration/postgresql/1.0.9-durable-business-task-engine.sql) · [验证](../../sql/migration/postgresql/1.0.9-durable-business-task-engine-validation.sql) | [图像表](../../sql/migration/postgresql/1.0.9-image-asset-collection.sql) |

核对 `voglander.image.enabled`、`voglander.task.runtime-enabled` 和 `IMAGE_COLLECTION` 处理器的注册状态。区域规则另有调度开关。排查“规则已保存但未产图”时，依次检查调度、权限、区划绑定、设备与通道在线状态、取流租约和存储写入。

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
