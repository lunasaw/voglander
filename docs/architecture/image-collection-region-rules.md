# 区域采集规则的持久化接口

[专题架构](README.md) · [区划、通道绑定与历史查询](../image-collection-regions.md) · [离线目录](administrative-region-offline-seed.md)

定义接口可在无库存时保存规则；调度默认关闭。启用定义不表示已经开始采集。原有 `/api/v1/image-collection-tasks` 单设备通道接口不变。

- 所有接口只允许已启用的站点管理员，创建者从登录身份读取，不能由客户端指定。
- `POST /api/v1/image-collection-region-rules` 接收当前目录的 `regionCode`、`regionVersion`、`taskName` 和整数 `intervalSeconds`（30–86400），必须提供 `Idempotency-Key`。保存不依赖在线设备。相同键与相同配置重放同一规则；相同键不同配置返 409。已保存规则保留创建时区划路径。
- `GET /api/v1/image-collection-region-rules` 支持 `after` / `limit`，返回 `items` / `nextCursor`。`GET /api/v1/image-collection-region-rules/{id}` 返回定义。
- `POST /api/v1/image-collection-region-rules/{id}/disable` 持久停用。重复停用不重复增加修订号。定义仍可查看；不删除任何历史。
- SQLite 随应用启动自动应用幂等的 `1.0.22-image-collection-region-rule.sql`。MySQL / PostgreSQL 在部署前手动应用对应 `sql/migration/<方言>/1.0.22-image-collection-region-rule.sql`，没有示例写入或开关变更。

不能把此接口的 `ENABLED` 当作运行或抓图成功状态。

## 区域调度与验收边界

- `voglander.image.region-rules.scheduler-enabled` 默认关闭（还要求 `voglander.task.runtime-enabled=true`）；`GET /api/v1/image-collection-region-rules/capabilities` 用同一站点管理员范围返回 `schedulerEnabled`，只有持有图像采集创建权限的启用管理员才为 true。
- 足够授权后，规则与其显式绑定的区划后代匹配，且设备和通道都必须当前在线。无设备可先建规则，不生成伪任务。当前槽内晚到的合格通道可在后续扫描自动接入。重启只扫描当前槽，不追补缺失历史槽。
- SQLite 自动应用 1.0.23 调度迁移；其他数据库在明确开启此功能前应用对应 1.0.22 与 1.0.23 脚本。调度事务将规则/设备/通道/槽的唯一占位与既有单通道 ONCE 子任务、配置和关联一并写入。
- `definitionState` 表示配置启停；`executionState` 为 `SCHEDULER_DISABLED`、`DISABLED`、`WAITING_FOR_DEVICES` 或 `ELIGIBLE`。后两者来自最后一轮匹配观察（`lastEvaluatedAtMs`），不代表排队量、成功抓图或实时查询结果。
- 规则禁用、授权撤销、绑定变更和掉线会阻止尚未开始的区域子任务拿流。进入租约前以及调用抓图前再次检查；已经过最后一次检查并发出的设备请求不保证即时撤回。停止不会删历史。超过原时间槽的旧子任务不会补抓。
- 默认每约两秒轮询，每轮扫描最多四条定义，每条最多八次新派单尝试。未启用容量验收或外部设备接入；大规模长期运行要独立验证对账公平性、时延、派单记录的保留上限及跨方言并发。
