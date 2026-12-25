# 设备感知事件 V1.0 后端实施方案

[开发规范入口](README.md) · [模块边界](../architecture/boundaries.md) · [数据规则](data-rules.md) · [接口规则](api-rules.md) · [事件契约 V1.0](../contracts/device-event/v1/README.md)

## 文档状态

- 状态：已按最新 `#527` 契约基线完成审核修订，进入实现前方案冻结
- 平台基线：`dev` `293b530d93dfece15f9f1fad73ce35febed31f7e`
- 参照契约 PR：`#527`（`docs/device-event-v1-contract`，提交 `f4b2e5f57c15900feeb60da13dbcdfe1236b10bc`）
- 契约目录：[`docs/contracts/device-event/v1/`](../contracts/device-event/v1/README.md)（版本 `device-event-v1.0`，摘要清单见 [`MANIFEST.json`](../contracts/device-event/v1/MANIFEST.json) 与 [`SHA256SUMS`](../contracts/device-event/v1/SHA256SUMS)）
- 参照输入 SHA-256：
  - `README.md`：`d4ed4704b617112bbdd487d96bfe916793f212a3776c695ca4c4c26562757216`
  - `apifox-openapi.json`：`ba9eb50b5b70d2ec9230f0fa4c2992f2178534f24a894cf30ffec1b7eeaf51ed`
  - `sqlite.sql`：`8e225bdc2a58c8ec37cca7a03f750b968aefed1dbdbd3fdb440eac8e19ddd9db`
  - `mysql.sql`：`6e904b4432c56f94d89639c09b142ff5edc69a6e493f7ff2e6370533d2690419`
  - `postgresql.sql`：`753788c4131edaa0f84ae780d2885926cd7484e5530741be97585aa0bbfe83fe`
- 本文范围：后端架构落点、前置平台依赖、存储与迁移、HTTP 与 SSE 实施、协议适配、MockMvc 契约测试、PR 拆分、回退与交接
- 本轮行为：只提交方案文档，不修改业务代码、数据库迁移脚本、运行配置或共享 Apifox 快照

## 一、已确认的 Check 关键点与前置门禁

### 1. 四项前置平台基础设施依赖（契约 §09）

现网 Voglander 尚未具备以下四项平台基础设施。事件域编码启动前须另立前置契约或单站最小落地方案；未就绪前事件写入入口必须保持失败关闭（如记录 `REGISTRATION_IDENTITY_UNAVAILABLE`）：

| 前置依赖 | 现网现状 | 实施前必须落实的能力 |
| --- | --- | --- |
| 换代型设备/通道登记身份 | `tb_device` / `tb_device_channel` 无 `site_id`、`registration_id`、`channel_registration_id`；`DeviceRegistrationManager`、`DeviceRegistrationStore` 与 `OnvifDeviceManager.save` 修改 endpoint/node 时沿用原 UUID | 固定站点身份、同号换设备/换通道/换端点/换凭据时生成新登记身份、提供只读 `resolveEventSource(deviceId, channelId, registrationId, channelRegistrationId)`，事务锁来源行后二次核对版本 |
| 设备冻结时区 | `tb_device` 与 `tb_onvif_device` 无时区列 | 冻结设备级时区存储与读取接口，用于转换无偏移的设备时间；未配置时区时按契约置空 `occurred_at`（禁止使用服务器默认时区猜测） |
| 设备/通道与历史登记资源 ACL | 现网 RBAC 仅覆盖菜单/角色功能权限（`Device:Device:Query`），无设备/通道粒度与历史登记 ACL | 提供统一的资源授权判定接口（输入会话 `sid`、功能权限与事件经 `source_id` 回读的不可变 `(site_id, registration_id, channel_registration_id)`，返回 `ALLOW`/`DENY`），支撑 E13 部分通道权限与 E27 历史权限隔离 |
| 跨节点系统级 ONVIF 订阅租约 | `OnvifEventService` 仅为单节点操作员内存短期会话 | 持久化订阅租约、单来源单租约选主、跨节点共享 `subscriptionEpoch` 与只读 `currentSubscription(sourceId)`；严禁操作员临时 `subscribe/pull` 会话写入 V1 事件表 |

### 2. ONVIF 与 GB28181 协议上游门禁

- **ONVIF（`Onvif-Proxy`）**：`voglander-web/pom.xml` 当前锁定 `onvif-sdk.version=0.1.2`。按 `#527` 核验结果，**现网 `0.1.2` 与上游已发布的 `0.1.4`（`EventClient.pullDetailed`）均未满足无损输入门禁**：`0.1.4` 仍使用 `Map<String, String>` 存储 `Source`/`Key`/`Data`（会覆盖同名重复 `SimpleItem`）、`Xml.elements(..., 64)` 会静默截断超出 64 项而非拒收 `OVERSIZE`、`topic` 仅取纯文本丢失 XML 命名空间 URI，且未实现 `GetEventProperties`。在 `Onvif-Proxy` 新版本提供无损有序对拉取与 `GetEventProperties` 之前，正式 ONVIF V1 事件入口必须保持关闭并记录 `LOSSLESS_INPUT_UNAVAILABLE`；现有 ONVIF operator 接口与旧告警路径保持原行为。
- **GB28181（`Sip-Proxy` / `gb28181-server 1.8.10`）**：GB28181 V1 可先独立实现，但适配层必须显式处理两项 `1.8.10` 已知缺口：
  1. `AlarmNotifyMessageHandler` 发布 `ServerNotifyEvent` 时仅传 XML `<DeviceID>` 而丢弃 SIP 注册设备号 `deviceSession.getUserId()`——对于 NVR 子通道告警，`DeviceEvent.deviceId()` 实际携带通道编码，适配层必须结合唯一归属查询完成 `(deviceId, channelId)` 消歧（归属不唯一或不存在时整条拒收），或待上游增强透传 SIP 注册设备号；
  2. `gb28181-common 1.8.10` 的 `DeviceAlarmNotify` 未绑定 `<AlarmDescription>`，上游升级前国标事件 `description` 固定写入 `null`。

### 3. Apifox 共享契约双仓交接

`#527` 已在 Apifox Voglander 项目 `6629203` / 分支 `6336767` / 模块 `5669278` / 目录 `102494920` 锁定 3 个 `developing` 状态 endpoint 与 17 条正式高级 Mock（均禁用 Mock.js 与模板，按 `X-Voglander-Scenario` 精确匹配），并导出 `apifox-openapi.json`：

- `device-event.v1.page`（`POST /api/v1/events/page`，endpoint `552102476`）：Mock `17931968`（success）、`17931970`（empty）、`17931975`（invalid）、`17931981`（unauthorized）、`17931986`（forbidden）、`17931991`（error）
- `device-event.v1.get`（`GET /api/v1/events/{eventId}`，endpoint `552102619`）：Mock `17931994`（success）、`17931999`（invalid）、`17932000`（unauthorized）、`17932005`（forbidden）、`17932006`（notFound）、`17932007`（error）
- `device-event.v1.types`（`GET /api/v1/events/types`，endpoint `552102655`）：Mock `17932008`（success）、`17932009`（invalid）、`17932010`（unauthorized）、`17932011`（forbidden）、`17932012`（error）

当前仓库的 `voglander-web/src/test/resources/apifox/shared/contract.json` 与 `lock.json` 尚未安装上述 V1 绑定。进入 HTTP 编码前必须按共享契约流程成对完成：

1. 前端仓运行 `pnpm apifox:freeze` 生成包含 17 个场景绑定键的共享 `contract.json` 与 `lock.json`；
2. 后端仓运行 `python3 -B scripts/backend-regression/shared_contract.py --install` 安装同版原始字节副本并核对 `exportSha256` 与 `sha256`；
3. 前后端各自独立合入共享契约 PR，再开展业务实现 PR；
4. 后端 MockMvc 契约测试统一通过 `SharedApifox` 按 17 个正式绑定键读取预期状态码与响应体，禁止手写本地 JSON 样例。

### 4. 数据库迁移与 SQLite 运行时外键

`sqlite.sql`、`mysql.sql`、`postgresql.sql` 为三库独立空库 DDL（68 列），禁止直接对已有生产库执行。已有库须采用版本化增量迁移（落盘于 `sql/migration/{sqlite,mysql,postgresql}/`，版本号顺延现网 `1.0.47-retire-protocol-lab.sql` 之后），不从 `tb_alarm` 回填历史事件，不删除或归档 source、event、signal：

- **SQLite**：通过 `voglander-repository/pom.xml` 将 `sql/migration/sqlite/*.sql` 打包至 `db/migration/sqlite/`，并接入 `SqliteSchemaContract` 的 `AdditiveMigration` 链（接续当前链末 `1.0.46-recording-storage`）。特别注意：**`sqlite.sql` 顶部的 `PRAGMA foreign_keys = ON;` 仅适用于独立空库 CLI，在 `SqliteSchemaInitializer.inTransaction` 的事务内执行会被静默忽略**，迁移脚本不得依赖事务内 PRAGMA。同时，现网 `SqlitePragmaConfig` 仅设置了文件级持久的 `journal_mode=WAL`，未设置连接级的 `foreign_keys`；因此必须在 SQLite 连接初始化层（事务外）对**每个应用写连接**开启并回读确认 `PRAGMA foreign_keys = 1`，并在开启前核验对既有旧表无历史孤儿外键阻断风险。
- **MySQL 8.4**：严格模式、`InnoDB`、`utf8mb4_0900_bin`、保持外键与 CHECK 约束生效；单独处理 DDL 隐式提交、升级前备份、残留核对与独立回退脚本。
- **PostgreSQL 17**：UTF-8、`COLLATE "C"`、STORED 生成列，使用事务化迁移脚本与独立回退脚本。

### 5. SSE 部署门禁与兼容边界

- V1 事件 SSE 在多节点环境必须使用 `sse.type=redis`（`RedisBackedSseEventBus`），并补充多节点配置启动门禁：多节点启用事件功能而仍配置 `sse.type=local` 时阻断或明确拒绝事件功能；单节点明确部署允许 `local` 模式。
- 严格遵循 API-01 兼容红线：
  - 旧告警接口、`tb_alarm`、告警确认、级联及 `alarm.new` 语义保持不变；
  - `/api/v1/stream/events` 的既有 `device`、`live`、`alarm` 默认主题、`ping` 心跳与未登录 `401 / 600106` 保持不变；
  - 新增 `motion.detected` 与旧告警完全独立，确认告警不结束事件，事件结束不确认告警。

## 二、现网源码事实基线（已核验 `dev` `293b530d`）

### 1. GB28181 入站事件调用链

```text
VoglanderBusinessNotifier (voglander-integration)
  -> ShardDispatcher (voglander-manager)
  -> EventShard (voglander-manager)
  -> InboundEventDispatcher (voglander-manager)
  -> ProtocolEventHandler [SPI] (voglander-manager)
  -> Gb28181ProtocolHandler (voglander-integration)
```

核验锚点如下：

- `voglander-client/src/main/java/io/github/lunasaw/voglander/client/domain/event/DeviceEvent.java:19-87`：承载 `protocol`、`group`、`name`、`deviceId`、`correlationId`、`timestampMs`、`payload`、`nodeId`，不含站点、登记代次、来源指纹或去重键。
- `voglander-integration/src/main/java/io/github/lunasaw/voglander/intergration/wrapper/gb28181/notifier/VoglanderBusinessNotifier.java:34-69`：`@Async("sipNotifierExecutor")`，轻量翻译 `GatewayEvent` 为 `DeviceEvent` 并投递 `ShardDispatcher`。
- `voglander-manager/src/main/java/io/github/lunasaw/voglander/manager/event/ShardDispatcher.java:36,50-77,95-118,128-160`：默认 16 分片、单分片队列 2000，按 `deviceId -> correlationId -> type` 选片并保证同键 FIFO。
- `voglander-manager/src/main/java/io/github/lunasaw/voglander/manager/event/InboundEventDispatcher.java:24-47`：按协议查找 `ProtocolEventHandler` 实现。
- `voglander-integration/src/main/java/io/github/lunasaw/voglander/intergration/wrapper/gb28181/handler/Gb28181ProtocolHandler.java:67-170,614-628`：实际位于 **`voglander-integration`**；`handleAlarm`（`:614-628`）读取顶层 `payload` 字段并以 `LocalDateTime.now()` 写入 `AlarmManager`，再发布 `AlarmCreatedEvent`。

### 2. 旧告警与异常映射参照

- `voglander-manager/src/main/java/io/github/lunasaw/voglander/manager/manager/AlarmManager.java:31-71`
- `voglander-repository/src/main/java/io/github/lunasaw/voglander/repository/entity/AlarmDO.java:29-85`
- `voglander-web/src/main/java/io/github/lunasaw/voglander/web/api/alarm/controller/AlarmController.java:21-49`
- `voglander-web/src/main/java/io/github/lunasaw/voglander/web/interceptor/JwtAuthInterceptor.java:26-120`：Bearer-only 路由分支（`role`/`onvif`/`orchestration`/`export`/`archives`）统一返回 HTTP `401 / 401`（`未登录或 token 已过期`）与 `403 / 403`（`无权限执行此操作`）。
- `voglander-web/src/main/java/io/github/lunasaw/voglander/web/api/live/controller/RecordingArchiveController.java:94-107`：控制器局部 `@ExceptionHandler` 独立映射 HTTP 状态码的既定范式，避免改动 `GlobalExceptionHandler`（`voglander-web/src/main/java/io/github/lunasaw/voglander/web/exception/GlobalExceptionHandler.java`）影响旧路由。

### 3. SSE 现有链路与增量缺口

- `voglander-web/src/main/java/io/github/lunasaw/voglander/web/config/ResourcesConfig.java:60-70`：显式将 `/api/v1/stream/events` 排除出 `JwtAuthInterceptor`（并非拦截器内部分支）。
- `voglander-web/src/main/java/io/github/lunasaw/voglander/web/api/sse/controller/SseController.java:24-46`：仅通过 `@RequestParam(required = false) String token` 调用 `AuthenticatedUserResolver.resolveToken(token)`；未显式输出 `Cache-Control: no-store` 与 `X-Accel-Buffering: no`，也未校验保留命名空间 `event` 的非法前缀。
- `voglander-web/src/main/java/io/github/lunasaw/voglander/web/api/auth/AuthenticatedUserResolver.java:13-44`：已提供 `resolveBearer` 与 `resolveToken`，未登录抛出 `LOGIN_REQUIRED`（`401 / 600106`）。
- `voglander-common/src/main/java/io/github/lunasaw/voglander/common/util/JwtUtils.java:110-126`：已提供 `JwtUtils.Session(userId, id, expiration)` 与 `parseSession(token)`，可供 SSE 绑定 `sid` 与过期时间。
- `voglander-service/src/main/java/io/github/lunasaw/voglander/service/sse/SseEvent.java:20-49`：仅有 `topic`、`data`、`originId`，缺少可选 `id` 字段。
- `voglander-service/src/main/java/io/github/lunasaw/voglander/service/sse/SseSubscriptionContext.java:16-38`：仅有 `emitterId`、`userId`、`topics`，缺少 `sid` 与会话过期时间。
- `voglander-service/src/main/java/io/github/lunasaw/voglander/service/sse/SseDeliveryAuthorizer.java:9-23`：仅做前缀主题匹配，尚无会话有效性、功能权限与历史资源 ACL 判定。
- `voglander-service/src/main/java/io/github/lunasaw/voglander/service/sse/LocalSseEventBus.java:36-136` 与 `RedisBackedSseEventBus.java:50-235`：尚未发送 SSE `id:` 行，且尚无会话撤销/过期时的主动 `complete()` 与 emitter 回收机制。

### 4. ONVIF 与数据库基础设施现状

- `voglander-web/src/main/java/io/github/lunasaw/voglander/web/api/onvif/OnvifEventController.java:16-59`、 `OnvifEventService.java:80-175`、`OnvifAlarmNotifications.java:29-98`、`OnvifEventServiceTest.java:30-67`：操作员短期内存会话与旧正向告警风格，不能替代正式系统级订阅与无损输入。
- `voglander-repository/src/main/java/io/github/lunasaw/voglander/repository/config/SqliteSchemaContract.java:18-540`、`SqliteSchemaInitializer.java:26-140`、`SqlitePragmaConfig.java:44-82`：SQLite 结构预检、事务内增量迁移与 WAL 配置入口。
- `voglander-repository/src/main/java/io/github/lunasaw/voglander/repository/cache/redis/RedisLockUtil.java:30-344`：分布式锁工具，注意 `lock`/`tryLock`/`acquireForWrite` 自动加 `DCS_LOCK_` 前缀，仅 `tryAcquireBusinessKey` 使用原始键名。
- `voglander-web/src/test/java/io/github/lunasaw/voglander/architecture/TechnicalSchedulerArchitectureTest.java:139-207`：所有 `@Scheduled` 类必须标注 `@TechnicalScheduler` 并在该白名单登记。

## 三、V1 领域模型、时间公式与状态机

### 1. 领域范围

V1 仅新增编码为 `motion.detected`（名称 `移动侦测`）的设备感知事件。告警、抓拍、录像、算法事件、跨协议融合、旧告警与旧 ONVIF operator 会话保持独立。

### 2. 内部输入 `DeviceSignal`

现有 `DeviceEvent` 保留为兼容入站信封。协议适配层先校验登记归属并归一化为内部 `DeviceSignal`，再经端口提交事件域处理。`DeviceSignal` 必须包含：

- `siteId`（登记服务确认，禁止用 `nodeId` 代替）
- `registrationId`（换代型设备登记身份）
- `channelRegistrationId`（存在 `channelId` 时必填，无通道时必须为 `null`）
- `deviceId`、`channelId`（可选）
- `captureEpoch`（平台观测代次）与 `subscriptionEpoch`（ONVIF 状态输入必填）
- `receivedAt`（UTC 定宽纳秒文本，接收入口首次生成一次，重试沿用原值）
- 协议规范事实：`protocol`（`GB28181`/`ONVIF`）、`signalType`（`TRIGGER`/`SNAPSHOT`/`ACTIVE`/`INACTIVE`）、`active`、`originalType`、稳定来源输入（供计算 `src1` 与 ONVIF `skey1`）、`sourceNotificationId`、`sourceEventId`、`sourceSequence`、`sequenceScope`、可信设备时间 `occurredAt`、白名单诊断属性（编码为 `attr1`）

### 3. 事件线字段、时间与 `sourceKey` 规则

- `eventId`：32 位小写十六进制 UUID 字符串，平台生成且全程不变。
- `eventType="motion.detected"`、`eventName="移动侦测"`、`sourceType="DEVICE"`、`protocol` 为 `GB28181` 或 `ONVIF`。
- `eventMode` / `status`：`INSTANT` 仅配 `OCCURRED`（`revision` 恒为 1）；`DURATION` 仅配 `ACTIVE`、`ENDED`、`UNKNOWN`（`UNKNOWN`/`ENDED` 的 `revision >= 2`）。
- `revision`：正整数，HTTP 与 SSE 序列化为十进制字符串，按整数比较。
- **可空字段显式输出 `null`**，禁止省略或用空串/0 替代。
- **存储与线时间**：内部与存储使用第 14 节定宽 UTC 纳秒文本 `YYYY-MM-DDTHH:mm:ss.fffffffffZ`（年份 `0001–9999`）；HTTP 与 SSE 回读向下截断为有符号 64 位 Unix 毫秒整数（`int64`），禁止将截断值写回存储。设备时间须在平台接收时刻前后 24 小时内，无偏移时间仅按冻结设备时区转换，回拨或非法日历均按不可信处理并记录 `UNTRUSTED_DEVICE_TIME`。
- **`durationMs` 精确公式**：仅持续事件在 `occurredTime` 与 `endedTime` 均有值且终点不早于起点时，**固定按截断后的线毫秒差值 `endedTime - occurredTime` 计算**，严格保证 `occurredTime + durationMs == endedTime`；`INSTANT`、`ACTIVE`、`UNKNOWN` 或任一端点不可信时返回 `null`。
- **`sourceKey` 与 `originalType`**：
  - 国标：`originalType` 固定为 `GB28181/Notify.Alarm;AlarmMethod=5;Info.AlarmType=2`，`sourceKey` 固定为 `null`。
  - ONVIF：`originalType` 固定为 `ONVIF/<namespace-uri>/<local-path>`（不含 XML 前缀），`sourceKey` 固定为第 14 节 `skey1` 规范化字节序列的 64 位小写十六进制 SHA-256 摘要。
- **不可变快照字段**：`deviceName`、`channelName`、`description`、`sourceLevel` 仅在首次创建事件时写入快照，后续通知变化只进诊断，不改事件、不升 `revision`、不推 SSE。

### 4. 状态机与并存恢复（含 E26）

- **GB28181**：每份通过策略与嵌套字段校验的 `TRIGGER` 创建一条 `INSTANT / OCCURRED` 事件（`revision = 1`），无结束状态迁移，无合并窗口。
- **ONVIF**：
  - `SNAPSHOT`（`Initialized`）只更新来源基线与序号作用域，写 `tb_event_signal(outcome=BASELINE)`，不建事件、不结束事件；
  - 尚无活动事件且当前基线不为真时，明确新 `ACTIVE` 创建 `DURATION / ACTIVE`（`revision = 1`）；基线已为真时重复 `ACTIVE=true` 可写 `BASELINE` 但不建事件、不升版本、不发 SSE；
  - 同源已有 `ACTIVE` 时，更新的 `ACTIVE` 仅在有效观测时间推进时刷新 `last_observed_at` 并升 `revision`（`outcome=UPDATED`）；仅推进内部顺序时保持原 `revision`（`outcome=OBSERVED`），不发 `event.updated`；
  - 匹配的 `INACTIVE` 将事件转为 `ENDED`，`revision + 1`；可信恢复时间同时写 `last_observed_at` 与 `ended_at`（若可靠序号证明恢复但设备时间回拨，保留原 `last_observed_at` 不倒退，允许转 `ENDED` 且 `ended_at = null`）；
  - `Deleted`、订阅失效、设备离线或确认观测缺口作为独立控制输入处理（不写 `tb_event_signal`），递增 `capture_epoch`、来源进 `GAP`、活动事件转 `UNKNOWN`（`revision + 1`，`ended_at = null`）；
  - **跨中断恢复与 E26 并存规则**：状态型通知**先按 `correlation_key`（`move1`）查找事件**，不得仅按 `active_slot = 1` 选目标。当历史 `UNKNOWN` 事件 A 与新 `ACTIVE` 事件 B 在同一 `source_id` 下并存时：
    - 命中 A 的 `INACTIVE` 按 **A 自身保存的 `(last_sequence, sequence_scope, last_order_at)`** 配合跨中断复位安全序号判序（不被 B 推进后的来源水位阻断）；通过后将 A 更新为 `ENDED` 并写 `tb_event_signal(outcome=UPDATED)`，同时**保持 `tb_event_source_state.baseline_active = 1` 与 B 的 `ACTIVE` 状态不变且不回退来源顺序水位**；
    - 命中 A 的 `ACTIVE` 与 B 冲突时，拒绝修改 A、B 或来源状态，不写 `tb_event_signal`，记录 `MULTIPLE_ACTIVE`；
    - 无唯一匹配事件的恢复仅在当前来源无冲突活动事件时更新来源基线并记录 `UNMATCHED_RECOVERY`。

## 四、数据库、去重策略、并发与清理

### 1. 三张表与 68 列契约

严格对齐 `#527` 三份 DDL 与 `MANIFEST.json`：**共 68 列（`tb_event_source_state` 22 列、`tb_event` 28 列、`tb_event_signal` 18 列）**、3 个主键、5 个唯一约束、3 个复合/单列外键、4 个 STORED 生成列（`channel_ref`×2、`active_slot`、`search_at`）、12 个 CHECK 约束与 7 个通用索引（MySQL 另含 `ix_ev_binding`）：

- `tb_event_source_state`（22 列）：持久化不可变的 `(site_id, registration_id, channel_registration_id)`、`source_fingerprint`/`source_identity`、**不可变列 `dedup_strategy`（`S(12)`）**、连续性 `continuity`、基线与最新有效顺序水位。`ck_es_state` 强制约束 `GB28181 -> ('gb1','id1')`、`ONVIF -> ('id1','on1-seq','on1-time')`。
- `tb_event`（28 列）：保存事件当前版本与归属快照；历史登记授权通过 `fk_ev_source`（`source_id`）回读 `tb_event_source_state` 的不可变登记身份。
- `tb_event_signal`（18 列）：前 7 列长期保留去重凭据，第 8 列 `detail_cleared_at`，后 10 列可按策略整组置空。

### 2. 来源身份与不可变 `dedup_strategy`

- 所有摘要（`src1`、`skey1`、`id1`、`gb1`、`on1-seq`、`on1-time`、`move1`）及 `attributes_text`（`attr1`）均按契约 §14 无分隔符定长 UTF-8 编码（`N` / `S<8位HEX>` / `L<8位HEX>`）计算，动态 `Zone` 与算法输出禁止进入 `source_identity`。
- **`dedup_strategy` 锁定与禁止回退**：在来源首次创建时固定并持久化到 `tb_event_source_state.dedup_strategy`，全生命周期不可修改，跨重启与多节点严格按既定策略计算 `dedup_key`，**禁止按单包字段有无在 `gb1`/`id1`/`on1-seq`/`on1-time` 间动态降级**。
  - 国标默认 `gb1`：缺 `AlarmTime` 或时间不可信时必须整条拒收并记录 `UNTRUSTED_DEVICE_TIME`；仅来源显式固定 `id1` 时，才允许无 `AlarmTime` 采纳并置 `occurredTime = null`、`timeSource = RECEIVED`（仍记录 `UNTRUSTED_DEVICE_TIME`）。
  - ONVIF 固定为 `id1`、`on1-seq` 或 `on1-time` 之一，缺该策略必需字段时直接拒收。
- 处理顺序固定为：`来源与登记核验 -> 按既定 dedup_strategy 查重 -> 判序（优先 correlation_key 命中 A 的自身水位，否则来源水位） -> 更新来源 -> 写事件 -> 写完整通知 -> 提交 -> afterCommit 发 SSE`。
- 重复重放不新建事件、不升版本、不发 SSE；明细未清理时核对可比事实，冲突时拒绝并记录 `DEDUP_FACT_CONFLICT`；明细清理后只保证 `(source_id, dedup_key)` 幂等。所有拒收、过时、漂移、冲突、超预算输入均不写 `tb_event_signal`，仅写符合 §14 脱敏字段集合的结构化日志与指标（含 15 个规范 `diagnosticCode`）。

### 3. 本地事务、锁顺序与重试

- 每份通知在一个本地事务内完成，锁顺序固定为：**来源行 -> 目标事件行 -> `uq_sg_dedup` 唯一键插入**。
- MySQL / PostgreSQL 使用行锁与基于 `state_version` / `capture_epoch` / `revision` 的条件更新；SQLite 使用 `BEGIN IMMEDIATE` 且确保连接层事务外已开启 `PRAGMA foreign_keys = ON`。
- 死锁、序列化冲突、SQLite `BUSY` 与唯一键竞争仅重试当前事务，最多 3 次指数退避；冲突回读与唯一键命中核验必须在**新事务**内完成；条件更新影响行数为 0 时回滚并重读；超限返回可重试失败且禁止发布 SSE。
- 事务提交后通过 `TransactionSynchronizationManager.afterCommit` 发布 SSE，投递失败不回滚事务。

### 4. `tb_event_signal` 明细保留清理

- 配置项（与 `#527` §16 逐字一致）：
  - `voglander.event.signal-detail-retention-days`：正整数（单位连续 24 小时）；未配置时暂停清理；非法值（`<=0` 或无法解析）**拒绝生效并记录配置错误，不得解释为立即清空**。
  - `voglander.event.signal-detail-retention-interval`：默认 `15m`，必须为正时长；**应用启动不立即清理**。
- 调度与架构门禁：清理任务类必须标注 `@TechnicalScheduler(category = TechnicalScheduler.Category.MAINTENANCE)`，并在 `TechnicalSchedulerArchitectureTest.expectedSchedulers()` 白名单登记。
- 多节点锁与批处理：
  - Redis 模式使用业务锁键 `voglander:event:signal-retention`；由于 `RedisLockUtil.lock/tryLock/acquireForWrite` 会自动拼接 `DCS_LOCK_` 前缀，实施须明确调用 `RedisLockUtil.tryAcquireBusinessKey("voglander:event:signal-retention", ttlSeconds)`（或统一封装并对齐锁键约定），在**批处理循环外层**持锁并在必要时调用 `renew` 续租，避免与单批短事务绑定导致提前释锁或 30 秒边界易主；
  - 默认每批 500 行、单轮最多 30 秒，按 `(received_at, signal_id)` 升序选取 `detail_cleared_at IS NULL AND received_at < cutoff` 的主键，每批独立短事务；
  - 单条条件 UPDATE 必须同时校验 **`detail_cleared_at IS NULL AND received_at < cutoff AND now >= received_at`**（防止时钟回跳触犯 `ck_sg_detail` 的 `detail_cleared_at >= received_at` 约束），一次清空 10 列明细并写 `detail_cleared_at = now`；不删除行、不产生事件变更或 SSE。

## 五、HTTP、SSE 与协议适配细则

### 1. HTTP 三接口与独立错误映射

- 新增接口：
  - `POST /api/v1/events/page`
  - `GET /api/v1/events/{eventId}`（静态路由 `/api/v1/events/types` 优先匹配）
  - `GET /api/v1/events/types`
- **鉴权接入**：三个接口统一加入 `JwtAuthInterceptor` 的 Bearer-only 分支（按事件控制器 `HandlerMethod` 或精确路径匹配），仅接受 `Authorization: Bearer <token>`（忽略 query/body 中的 `token`），校验功能权限 `Device:Device:Query`；控制器与服务层再基于 `source_id -> tb_event_source_state.(site_id, registration_id, channel_registration_id)` 执行历史资源授权。
- **请求校验门禁**：
  - `POST /api/v1/events/page`：`page` 为 `1–100000`（默认 `1`），`size` 为 `1–100`（默认 `20`），`deviceId`/`channelId` 长度 `1–64` 且禁纯空白，`channelId` 存在时必须提供 `deviceId`，`from`/`to` 为 `[-62135596800000, 253402300799999]` 内有符号 64 位毫秒整数且按 `[from, to)` 过滤（`from >= to` 拒绝）；空对象 `{}` 合法，空正文拒绝；未知字段、显式 `null`、空串、纯空白、错误类型、未知枚举全部拒绝。
  - `GET /api/v1/events/{eventId}`（`eventId` 1–64 字符）与 `GET /api/v1/events/types`：**携带任意查询参数一律返回 `400 / 600001`**。
- **状态码与错误体映射**（401/403 由 `JwtAuthInterceptor` 与资源授权层输出；400/404/500 由事件控制器自身 `@ExceptionHandler` 独立映射，遵循 `RecordingArchiveController` 模式，严禁改动 `GlobalExceptionHandler` 旧行为）：
  - 参数非法/未知字段/未知查询参数/越界：`HTTP 400 / 600001`（`{"code":600001,"msg":"请求参数无效"}`）
  - 未登录/缺少或无效 Bearer：`HTTP 401 / 401`（`{"code":401,"msg":"未登录或 token 已过期"}`）
  - 缺少 `Device:Device:Query` 或资源范围不足：`HTTP 403 / 403`（`{"code":403,"msg":"无权限执行此操作"}`）
  - 详情不存在或无权查看：`HTTP 404 / 404`（`{"code":404,"msg":"事件不存在"}`）
  - 未预期异常：`HTTP 500 / 500`（`{"code":500,"msg":"操作失败"}`）
  - 所有失败响应**不得包含 `data` 字段**。
- **排序与响应**：列表按存储层全精度纳秒 `search_at = COALESCE(occurred_at, received_at)` 降序、再按 `event_id` 字典序降序（同毫秒不同纳秒项以内部纳秒为准，因此输出截断毫秒后同毫秒项 `eventId` 不一定严格降序）；列表与详情返回完全一致的核心线字段集合，可空字段显式输出 `null`。

### 2. SSE 增量改造（`/api/v1/stream/events`）

保留现有 `device`、`live`、`alarm` 默认主题、查询参数 `token`（并可兼容 `Authorization: Bearer`）及未登录 `401 / 600106`（`Content-Type: application/json`），在此基础上补齐 `#527` 要求的 4 项增量能力：

1. **安全响应头**：显式输出 `Content-Type: text/event-stream;charset=UTF-8`、`Cache-Control: no-store`、`X-Accel-Buffering: no`。
2. **保留命名空间 `event` 校验与建连边界**：
   - 事件主题仅允许精确订阅 `event.created`、`event.updated`；包含 `event`、`event.*`、`event.created.*`（含与既有主题混写如 `topics=device,event`）时，在建连阶段整体返回 **`HTTP 403 / 403` 且强制 `Content-Type: application/json`**（即使客户端请求 `Accept: text/event-stream`）；
   - 用户缺少 `Device:Device:Query` 但精确订阅 `event.created`/`event.updated` 时，沿用既有开放建连边界（不阻断同连接上的 `device`/`live`/`alarm`），所有事件帧在投递前全部丢弃。
3. **事件帧 `id` 与跨节点透传**：`SseEvent` 新增可选 `id` 字段，`LocalSseEventBus` 与 `RedisBackedSseEventBus` 对 `event.created`/`event.updated` 输出 `id: <eventId>:<revision>`（Redis Pub/Sub JSON 编解码完整保留 `id`），既有非事件主题继续省略 `id`；保留既有 `ping` 心跳帧：

```text
event: event.created
id: 6f5a0e2b49d246a0b6ebf5f8899b3a11:1
data: {"eventId":"6f5a0e2b49d246a0b6ebf5f8899b3a11","eventType":"motion.detected","revision":"1"}

event: event.updated
id: 6f5a0e2b49d246a0b6ebf5f8899b3a11:3
data: {"eventId":"6f5a0e2b49d246a0b6ebf5f8899b3a11","eventType":"motion.detected","revision":"3"}

event: ping
data:
```

4. **动态会话/资源授权与主动断连回收**：`SseSubscriptionContext` 保存来自 `JwtUtils.Session` 的 `sid` 与过期时间；每条事件帧投递前重新核验 `sid` 未注销且未过期、`Device:Device:Query` 及历史登记资源 ACL；会话已注销或过期时，双总线主动调用 `emitter.complete()` 并移除该连接。无服务端历史补发，`Last-Event-ID` 仅入诊断。

### 3. GB28181 与 ONVIF 协议适配边界

- **GB28181**：仅接受 `Notify.Alarm` 且 `AlarmMethod=5`、`Info.AlarmType=2`（嵌套读取）；旧告警分支继续独立运行且与 V1 各自拥有独立幂等边界，任一分支失败不得导致另一分支重复入账；适配层按 §一.2 处理 `1.8.10` 的 NVR 子通道归属消歧与 `description = null`。
- **ONVIF**（受 §一.2 无损输入门禁控制，未达标前关闭正式入口）：
  - 仅接受规范命名空间 `http://www.onvif.org/ver10/topics` 下的 `RuleEngine/CellMotionDetector/Motion`（属性 `IsMotion`）与 `VideoSource/MotionAlarm`（属性 `State`）；
  - `GetEventProperties` 主题前缀确认结果必须与正式系统级订阅绑定保存，主题确认、订阅代次或持有节点变化时拒收旧订阅通知；
  - `PropertyOperation` 区分大小写（`Initialized`/`Changed`/`Deleted`），布尔值按 XML Schema `whiteSpace=collapse` 折叠后仅接受小写 `true`/`false`/`1`/`0`；
  - 解析预算固定为最多 64 个 `Source`、64 个 `Key`、128 个诊断属性、单名/值最多 256 Unicode 字符、主题最多 8 段且总长最多 512 字符，超限整条拒收 `OVERSIZE` 不截断。

## 六、Maven 模块归属与分层落点（严格遵循 ARC-01 / SPI-01 / ORM-01）

按现网 Maven 编译依赖矩阵（`voglander-integration -> common, client, manager`；`voglander-service -> common, client, manager, integration`；`voglander-web -> service, integration`），严禁 `voglander-integration` 反向依赖 `voglander-service` 或 `voglander-manager` 导入 `voglander-integration`：

| 模块 | 落点组件与职责 | 依赖方向与红线 |
| --- | --- | --- |
| `voglander-common` | 事件枚举、规范诊断码（15 项）、错误常量、配置常量 | 无项目内依赖，不含持久化或编排逻辑 |
| `voglander-client` | 内部入站契约 `DeviceSignal`、`DeviceSignalGapControl`、入站写入端口 `DeviceSignalIngestPort`（或落于 `voglander-manager`）与只读查询 DTO | 跨模块稳定契约，不含具体 Handler 或 DO |
| `voglander-repository` | `tb_event_source_state`/`tb_event`/`tb_event_signal` 的 DO、Mapper/Store、三方言条件 SQL、行锁与分页投影、retention 清理 SQL、SQLite 迁移注册与外键连接校验 | 仅承载持久化边界，不依赖业务服务与 HTTP |
| `voglander-manager` | 领域纯计算（`src1`/`skey1`/`dedup_key`/`move1`/`attr1` 编码、可信时间与 `durationMs`、状态机转移判据）+ `DeviceEventManager`（单库事务、固定锁序、条件更新、最多 3 次冲突重试、写后回读、`afterCommit` 发布内部 `Spring ApplicationEvent`）+ `DeviceSignalIngestPort` 事务落库入口 | 不暴露 DO/Wrapper 给上层，不导入 `voglander-integration` 或 `voglander-service` |
| `voglander-integration` | `Gb28181ProtocolHandler` 保留旧 `handleAlarm`，新增独立 V1 分支：读取嵌套 `Info.AlarmType=2` & `AlarmMethod=5`，完成归属消歧与 `DeviceSignal` 归一化后，在 `ShardDispatcher` 同分片线程内同步调用 `DeviceSignalIngestPort` | **禁止反向引用 `voglander-service`**；保持与旧告警幂等隔离 |
| `voglander-service` | `DeviceEventQueryService`（组合历史登记资源 ACL 与只读分页/详情/类型查询）、`DeviceEventSseBridge`（监听提交后事件并组装 `SseEvent(topic, id, data)` 投递 `SseEventBus`）、`SseDeliveryAuthorizer`/双总线增量改造、多节点 SSE 启动门禁、`DeviceEventSignalRetentionScheduler`（`@TechnicalScheduler(MAINTENANCE)`）与未来系统级 ONVIF 订阅租约调度 | 不直接访问 Mapper、DO、Wrapper 或 JDBC |
| `voglander-web` | `DeviceEventController`（三 HTTP 接口、严格参数/未知字段/未知 query 校验、局部 `@ExceptionHandler`）、`DeviceEventWebAssembler`、`JwtAuthInterceptor` Bearer-only 接入、`SseController` 响应头与 `event` 前缀拦截 | 禁止访问 Mapper/DO/JDBC，不改动 `GlobalExceptionHandler` 旧路由映射 |

> 说明：现有 `DeviceAgreementService -> DeviceCommandService` 与 `MediaProtocolRouter -> MediaProtocolHandler` 在 V1 无下行命令与媒体扩展，保持原行为不变。

## 七、Mock 契约测试清单（进程内 MockMvc + 隔离存储）

所有 HTTP 契约用例均通过进程内 MockMvc 调用真实候选 Controller、拦截器、校验、服务与异常映射，输入与预期响应通过 `SharedApifox` 对齐同版 Apifox 共享快照（17 条正式绑定）；存储层测试在隔离库覆盖三方言约束与并发重试。

### 1. HTTP 查询、授权与参数门禁（覆盖 E13 / E19 / E21 / E27 与 17 条 Apifox Mock）

- `page` 成功（含非空事件项、显式 `null`、全精度纳秒同毫秒排序、空结果、超末页保留 `total`）、`get` 成功、`types` 成功；
- 缺少 Bearer / 格式错误 / 失效 token / query 或 body 传 token -> `401 / 401`（无 `data`）；
- 缺少 `Device:Device:Query` / 资源范围不足 -> `403 / 403`（无 `data`）；
- 部分通道权限看不到设备级事件、删除设备后历史登记仍可回读、同号换代新登记不继承旧权限、详情不存在与越权统一 `404 / 404`；
- 未知字段、显式 `null`、空串、纯空白、空正文、非法分页（`page=0`/`100001`、`size=0`/`101`）、`channelId` 缺 `deviceId`、`from`/`to` 越界及 `from >= to`、非法枚举、`get`/`types` 带任意未知查询参数 -> `400 / 600001`（无 `data`）；未预期异常 -> `500 / 500`。

### 2. 协议、状态机、去重与存储（覆盖 E01–E12 / E14–E18 / E20 / E22–E26 / E28–E29 与 D01–D13）

- GB28181 合法嵌套 `AlarmMethod=5` & `Info.AlarmType=2`、`gb1` 缺 `AlarmTime` 拒收 vs `id1` 采纳、NVR 子通道消歧与歧义拒收、`description=null`、旧告警独立幂等（E15）；
- ONVIF 无损输入门禁关闭验证（`LOSSLESS_INPUT_UNAVAILABLE`）；就绪后覆盖双主题、`PropertyOperation`、空白折叠与非法布尔、超预算 `OVERSIZE`、动态 `Zone` 隔离、`skey1` 摘要、`dedup_strategy` 不可回退、E26 A/B 并存恢复与 `MULTIPLE_ACTIVE`；
- 三库结构（68 列、`pragma_table_xinfo`、12 CHECK、外键生效含 SQLite 事务外 PRAGMA）、并发首建/同键/活动槽竞争、死锁与 SQLite `BUSY` 最多 3 次重试、新事务冲突回读、明细清理边界（含 `now >= received_at` 时钟回跳保护与非法配置拒效）。

### 3. SSE 与部署门禁（覆盖 E13 / E28 / E30）

- 响应头 `Cache-Control: no-store` & `X-Accel-Buffering: no`；非法 `event` 前缀与混写建连返回 `403 / 403` JSON；缺 `Device:Device:Query` 时精确订阅不阻断既有主题且丢弃事件帧；
- `event.created`/`event.updated` 输出 `id: <eventId>:<revision>` 与规范单行 JSON；既有主题不含 `id`；`ping` 保持空 `data:`；
- 事务回滚不发 SSE、提交后单次发布、重放与 `OBSERVED` 不发 SSE；`sid` 注销/过期主动关闭并移除 emitter；`local` 与 `redis` 模式跨节点透传与多节点 `local` 启动门禁。

## 八、实施阶段、PR 拆分与回退

### 实施阶段

1. **阶段一（前置契约与基础设施）**：冻结并落地 §一.1 四项前置平台能力（登记换代身份、设备时区、资源 ACL；ONVIF 租约可随 ONVIF 门禁单列），同时双仓成对合入含 17 条 V1 绑定的共享 `contract.json` 与 `lock.json`。
2. **阶段二（存储与迁移）**：提交三库版本化增量迁移脚本、SQLite `SqliteSchemaContract` 接入与运行时连接外键开启、DO/Mapper/Store 与 retention 清理调度器（含 `TechnicalSchedulerArchitectureTest` 白名单），完成 D01–D13 隔离库验证。
3. **阶段三（领域状态机与 GB28181 接入）**：提交 `DeviceSignal`、不可变 `dedup_strategy`、`src1`/`skey1`/`dedup_key`/`move1`/`attr1` 编码、状态机（含 E26）、`DeviceEventManager` 事务与重试、GB28181 V1 适配分支及 ONVIF 失败关闭门禁。
4. **阶段四（HTTP 与 SSE）**：先交付三 HTTP 查询接口、Bearer-only 拦截器接入与局部 `@ExceptionHandler`（对齐 17 条 `SharedApifox` 绑定）；再交付 SSE 四项增量改造与多节点部署门禁。
5. **阶段五（独立 QA 与交接）**：开发自验与独立 QA 在同一干净候选 SHA、同版共享快照下分别复跑并留证；待 `Onvif-Proxy` 无损版本与系统级订阅租约就绪后，另开 PR 解除 ONVIF V1 门禁。

### 推荐 PR 拆分

1. **PR-1（前置平台基础设施）**：换代登记身份 + 设备时区 + 历史资源 ACL 契约与实现
2. **PR-2（共享契约双仓成对 PR）**：`contract.json` + `lock.json`（17 条 V1 绑定）
3. **PR-3（迁移与仓储）**：三库增量迁移 + SQLite 连接外键开启 + 仓储 + retention 调度器与门禁
4. **PR-4（领域与 GB28181 接入）**：`DeviceSignal` 端口、状态机、事务重试、GB28181 V1 分支、ONVIF 关闭门禁
5. **PR-5（HTTP 查询接口）**：`DeviceEventController` + `JwtAuthInterceptor` Bearer-only + MockMvc 契约测试
6. **PR-6（SSE 增量与部署门禁）**：`SseController`/`SseEvent`/`SseSubscriptionContext`/双总线增量 + 多节点门禁
7. **PR-7（后续独立阶段）**：`Onvif-Proxy` 无损升级、跨节点 ONVIF 订阅租约与正式 ONVIF V1 启用

### 回退策略

- 应用代码按 PR 逆序回退，关闭 V1 写入入口后旧告警、旧接口与既有 SSE 主题不受影响；
- 数据库使用每套迁移配套的独立回退脚本（MySQL 提前备份并核对隐式提交残留），正常下线或临时关闭 V1 入口时保留已写入的 `tb_event_source_state`/`tb_event`/`tb_event_signal` 数据，不执行破坏性清表。

## 九、风险、未验证项与交接回执

### 主要风险

- 四项前置平台基础设施（尤其是换代登记身份与历史登记 ACL）尚未在现网落地，是 V1 编码的首要阻塞依赖；
- `Onvif-Proxy` 现网 `0.1.2` 与上游 `0.1.4` 均未满足无损输入与 `GetEventProperties` 门禁，ONVIF 正式采集排期依赖上游新版本；
- `Sip-Proxy / gb28181-server 1.8.10` 在 NVR 子通道告警丢失 SIP 设备号且未绑定 `AlarmDescription`，存在多通道同号归属歧义拒收风险；
- 在已有 SQLite 生产库对所有连接开启 `PRAGMA foreign_keys = ON` 需先回归既有旧表外键完整性；
- 多节点 Redis SSE 依赖 `sse.type=redis` 显式配置与启动门禁，避免误用 `local` 造成跨节点静默丢帧。

### 本轮未验证项

本轮为纯文档方案修订，以下项目均未执行，不得记作通过：

- `D01`–`D13`、`E01`–`E30` 业务与存储契约用例；
- SQLite / MySQL 8.4 / PostgreSQL 17 实库增量迁移与连接级外键压测；
- 双仓共享 `contract.json`/`lock.json` 安装与 MockMvc 17 场景回放；
- Redis Pub/Sub 跨节点 SSE 投递与会话撤销断连；
- GB28181 / ONVIF 协议报文回放、真实设备联调、前端联调与浏览器验证。

### 文档交接摘要

```text
参照契约 PR / SHA: lunasaw/voglander#527 (f4b2e5f57c15900feeb60da13dbcdfe1236b10bc)
平台基线分支 / SHA: dev (293b530d93dfece15f9f1fad73ce35febed31f7e)
契约输入摘要:
  - README.md:            d4ed4704b617112bbdd487d96bfe916793f212a3776c695ca4c4c26562757216
  - apifox-openapi.json:  ba9eb50b5b70d2ec9230f0fa4c2992f2178534f24a894cf30ffec1b7eeaf51ed
  - sqlite.sql:           8e225bdc2a58c8ec37cca7a03f750b968aefed1dbdbd3fdb440eac8e19ddd9db
  - mysql.sql:            6e904b4432c56f94d89639c09b142ff5edc69a6e493f7ff2e6370533d2690419
  - postgresql.sql:       753788c4131edaa0f84ae780d2885926cd7484e5530741be97585aa0bbfe83fe
需求与范围 | 设备感知事件 V1.0（仅 motion.detected）后端实施方案冻结；纯文档，不改代码/DDL/配置/共享快照
仓库与角色 | 提供方 lunasaw/voglander（后端）；消费方 lunasaw/voglander-vben-frontend；协议上游 Sip-Proxy / Onvif-Proxy；目标分支 docs/device-event-v1-contract（关联 PR #528）
离线核验命令 | git diff --check origin/docs/device-event-v1-contract；python3 -B scripts/governance/gate.py docs --base origin/dev；sha256sum -c docs/contracts/device-event/v1/SHA256SUMS；python3 -B scripts/backend-regression/shared_contract.py
```
