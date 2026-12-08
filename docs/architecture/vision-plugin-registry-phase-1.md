# Python 视觉插件：Java 注册与发布控制面

这是方案 #147 的 Java P1：不创建 worker，不处理 ZIP 字节，不以内部演练任务代替插件，不改变已有视觉任务。默认不注册路由/服务或自动开启库迁移。仅对批准环境配置 `voglander.vision-plugins.enabled=true`；`voglander.vision-plugins.site-key` 由部署固定，不能由 HTTP 参数越权切换。SQLite 在启用时幂等应用增量；MySQL/PostgreSQL 启用前执行对应的 `1.0.25-vision-plugin-registry.sql`。

- 管理端 `GET/POST /api/v1/vision/plugin-versions`，单版本 GET 与 `/{pluginId}/{version}/{approve|publish|revoke}`。POST 登记只接已审核上传的 opaque `uploadRef`、`zipSha256` 和 `Idempotency-Key`，管理动作只接 `expectedRevision`。同发布动作同修订重试返回已确认状态，其他并发冲突 409。列表按站点返回最多 100 条。
- `VisionPluginRegistry.TrustedIntake` 只供内部制品接收器实现：平台首先鉴权、核验 ZIP 内容、manifest v1、逐 profile 离线锁与哈希项；只返回已审核且绑定 site 的平台 receipt。无接线或无法解析就不登记；控制面不解压、不下载、不执行任何上传内容。
- `TrustedWorkerEvidence` 只供内部 runner 证明读取器实现，须验证平台可信 runner 的签名、构建 provenance、审核 scope 和实际设备/推理报告后才返回证明。内部验证读取绑定 site、插件、版本、ZIP/manifest 摘要；BUILT 固定每个 profile 镜像摘要；SELF_TESTED 要完整集合且与 BUILT 一致。无对外证明写入或 worker 触发端点。
- 生命周期为 `UPLOADED → VERIFIED → BUILT → SELF_TESTED → APPROVED → PUBLISHED → REVOKED`。只有后 3 个管理动作有 HTTP 路由；审批/发布不可跳过前置证明。撤销不重写历史，任务接入时必须调用 published-only 查询，不能回到未过滤版本接口；真正任务启停与 lease 回收属于后续集成。
- 后续接线要求：可信制品和证明提供器、逐目标真实离线构建/自检出证、管理审计事件和任务授权选择；跨节点 worker 与真实视频事件验收另行验证。本切片不允许运营环境借由伪造接线绕过硬门禁。

复跑：`mvn -pl voglander-web -am -Dtest=VisionPluginRegistryTest,VisionPluginRegistryControllerTest -Dsurefire.failIfNoSpecifiedTests=false test`。实测 SQLite 单例并发、重启和跨站点隔离；HTTP 管理授权、开关与无证据不可发布。MySQL/PostgreSQL 提供迁移 SQL，实际两种服务器连接与长期运行待验收。
