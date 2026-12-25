# Voglander 设备感知事件契约 V1.0

[文档总览](../../../README.md) · [协议映射](#协议映射) · [只读查询](#只读查询) · [三库 DDL](#三份完整-ddl) · [评审记录](#评审记录)

> **契约基线（待成对安装共享快照）**　本文是设备感知事件 V1.0 的规范性契约，业务、存储、HTTP 和 SSE 规则在本文统一维护。当前规范正文、三份独立空库 DDL、Apifox 三个 endpoint 定义与 17 条正式高级 Mock 以及 `apifox-openapi.json` 已完成审核修订并锁定；前后端共享的 `contract.json` 与 `lock.json` 仍待按跨仓流程成对生成并安装。实现前必须取得同版共享快照和跨仓交接摘要，不能使用未登记的接口或样例。E01–E30、D01–D13 以及 MySQL/PostgreSQL 空库实跑均尚未执行。

## 00　规范性约定与交接物

本节定义本契约的阅读方式和不可替代的交接物。除非另有说明，“必须”表示实现和验收的硬约束，“应该”表示推荐行为，“可以”表示不影响协议的实现选择。

### 规范性约定

- V1 只处理编码为 `motion.detected` 的设备感知事件。告警、抓拍、录像、算法结果和跨协议融合不属于本契约。
- HTTP 成功响应使用现有 `AjaxResult`，成功体固定包含 `code`、`msg` 和 `data`。失败体只包含 `code` 和 `msg`，不得带业务数据。
- HTTP、SSE 和数据库的字段集合、枚举、空值和错误映射以本文为准。旧接口、旧告警和既有 SSE 主题保持原行为。
- 契约文件、三份 SQL、Apifox 快照和交接记录必须使用同一版本号。任何一项摘要不一致都视为未冻结。

### 交接物清单

| 交接物 | 位置或标识 | 摘要规则 |
| --- | --- | --- |
| 规范正文 | 本 README | 完整文件 SHA-256 记录在 [`MANIFEST.json`](MANIFEST.json) 及跨仓交接单。 |
| SQLite 空库脚本 | [`sqlite.sql`](sqlite.sql) | 原始字节 SHA-256 记录在 [`SHA256SUMS`](SHA256SUMS) 与评审记录。 |
| MySQL 空库脚本 | [`mysql.sql`](mysql.sql) | 原始字节 SHA-256 记录在 [`SHA256SUMS`](SHA256SUMS) 与评审记录。 |
| PostgreSQL 空库脚本 | [`postgresql.sql`](postgresql.sql) | 原始字节 SHA-256 记录在 [`SHA256SUMS`](SHA256SUMS) 与评审记录。 |
| Apifox OpenAPI 导出 | [`apifox-openapi.json`](apifox-openapi.json) | 由项目 `6629203`、分支 `6336767`、模块 `5669278`、目录 `102494920` 导出，当前 SHA-256 为 `ba9eb50b5b70d2ec9230f0fa4c2992f2178534f24a894cf30ffec1b7eeaf51ed`。 |
| 本地交接清单 | [`MANIFEST.json`](MANIFEST.json) | 汇总基线提交、`README.md` 摘要、项目/分支/模块/目录、3 个 endpoint ID、17 条 Mock ID、OpenAPI 与 SQL 摘要及场景状态。 |
| Apifox HTTP 定义与 Mock | Voglander 项目 `6629203`、分支 `6336767`、模块 `5669278`、目录 `102494920` | 3 个 endpoint（状态 `developing`）及 17 条正式高级 Mock 已建立并回读。导出共享发布包时再以 `exportSha256` 和实际 `contract.json` 的 `sha256` 双摘要锁定。 |
| HTTP 操作键 | `device-event.v1.page`、`device-event.v1.get`、`device-event.v1.types` | 对应 Apifox endpoint `552102476`、`552102619`、`552102655`。 |
| SSE 样例键 | `device-event.v1.sse.created`、`device-event.v1.sse.updated`、`device-event.v1.sse.ping` | 作为 Apifox 文档样例和前端回放场景键，不把 SSE 当作 HTTP endpoint 响应替代。 |
| 场景输入 | `E01`–`E30`、`D01`–`D13` | 每个场景记录输入文件、原始字节 SHA-256、执行候选 SHA 和结论。 |

共享 `contract.json` 与 `lock.json` 快照尚未发布前，不得把本地 JSON、手写示例或历史回放文件标记为正式契约输入。共享快照在前端仓经 `pnpm apifox:freeze` 生成并在后端仓经 `shared_contract.py --install` 安装同版副本、且双仓分别合入共享契约 PR 后，再开始独立实现和契约测试。

## 01　设备感知事件契约 · 移动侦测

**业务基线 · GB28181 与 ONVIF · 仅限 `motion.detected`**

> 事件和告警独立。国标移动侦测没有结束信息时，记一次瞬时事件。确认告警不会结束事件，事件结束也不会确认告警。

### 用户会看到什么

| 输入 | 事件记录 | 时间和计数 |
| --- | --- | --- |
| 国标设备上报一次移动侦测，又重传同一份通知 | 1 条瞬时事件，状态为已发生 | 有发生时间就展示该时间。结束时间和持续时长均为空。 |
| ONVIF 同一规则先激活，随后仍激活，最后明确恢复 | 1 条持续事件，沿用同一 ID，从进行中变为已结束 | 用可信开始和恢复时间计算时长。连续激活不增加事件数。 |
| ONVIF 建立订阅时发现移动已经存在 | 同步当前状态，新增 0 条事件 | 不把订阅时刻当作移动开始时刻。 |
| ONVIF 进行中失去观测 | 原事件转为状态未知 | 不以离线时刻、超时阈值或最后观测时刻代填结束时间。 |

### 这次定下的边界

- **接入**　复用已登记设备的收报链路。国标接收主动告警通知，ONVIF 消费已授权订阅拉取的详细通知。仅处理移动侦测。
- **记录**　适配层向事件处理层提交标准通知。平台维护可查询的事件，授权用户可按来源查看历史并接收变更提醒。
- **隔离**　相同物理设备通过两种协议上报时，分别记账。V1 的数量表示平台事件记录数，不能据此推算现场发生了几次独立移动。
- **范围外**　不回填旧告警，不新增告警规则、自动抓拍、录像截取、天眼、算法接入或跨协议融合。沿用现有告警接口、开关、级联和 `alarm.new` 行为。

### 如何使用本版

第 02–05 节定义接入和事件行为，第 06 节给出 HTTP 与 SSE 线协议，第 07–08 节是验收判据。第 09–17 节给出三表存储契约、三种数据库的 DDL 与存储验收判据。接口发布、依赖升级、实现与实测仍需按交接记录另行交付。

## 02　协议通知如何进入平台

**DeviceSignal · 协议适配层提交的内部通知**

设备报文先经过站点和设备登记校验。协议适配层提取事实，事件处理层决定是否新建或更新事件。此处的对象名表示业务角色，不要求更名或替换已有 SDK 类。

ONVIF V1 的正式采集由平台按已登记设备创建系统级订阅，不由操作员页面的临时 `subscribe/pull` 会话产生业务事件。凭据只从已登记的安全凭据入口读取，不从事件接口或浏览器请求体接收。每个来源最多一个有效采集租约，续租和拉取由持有节点的调度器执行，订阅代次由登记服务生成并跨节点共享。租约丢失、续租失败或节点选主变化必须先确认观测缺口，再按第 04 节进入 GAP。实验订阅可以继续产生诊断，但不能写入 V1 事件表。

### 协议映射

| 来源 | 识别条件 | 归一结果 |
| --- | --- | --- |
| GB28181 | `Notify.Alarm` 且 `AlarmMethod=5`、`Info.AlarmType=2`。仅此组合进入 V1 | `TRIGGER`。取 `AlarmTime`，保留 SN、原始方式、类型和设备报告的级别。 |
| ONVIF | 规范主题 URI 为 `http://www.onvif.org/ver10/topics`，本地路径为 `RuleEngine/CellMotionDetector/Motion`，读取 `IsMotion` | 先取得 XML 的 `PropertyOperation`，再解析布尔值。 |
| ONVIF | 规范主题 URI 为 `http://www.onvif.org/ver10/topics`，本地路径为 `VideoSource/MotionAlarm`，读取 `State` | 同上。不同主题分别关联。 |

ONVIF 必须从原始 XML 或等价的无损 SDK 对象取得命名空间 URI、`PropertyOperation`、`Source`、`Key` 和属性值。当前 SDK 不能提供这些信息时，V1 事件入口必须拒绝启用，不能按短名、拉取次数或真值猜测。仅当订阅的 `GetEventProperties` 已把未绑定的 `tns1` 前缀确认映射到上述 URI 时，才允许接受同一订阅中的 `tns1:` 短名。其他 URI、未确认的前缀和未知本地路径均拒绝并记录脱敏诊断。

ONVIF 允许的无损输入固定如下。`PropertyOperation` 区分大小写，只接受 `Initialized`、`Changed` 和 `Deleted`。`RuleEngine/CellMotionDetector/Motion` 只读取属性名 `IsMotion`。`VideoSource/MotionAlarm` 只读取属性名 `State`。同一属性的 `Source`、`Key` 或值出现重复项时，适配器必须保留每一项并按第 14 节排序。无法判断是重复项还是 SDK 已经覆盖前值时拒收，不能把最后一个值当作唯一值。

| PropertyOperation | 属性值要求 | 事件结果 |
| --- | --- | --- |
| `Initialized` | 必须有一个经过 `whiteSpace=collapse` 的布尔值 | `SNAPSHOT`，只更新来源基线，不创建或结束事件。 |
| `Changed` | 必须有一个经过 `whiteSpace=collapse` 的布尔值 | `true` 生成或更新 `ACTIVE`，`false` 配对结束 `ENDED`。 |
| `Deleted` | 不得带布尔值或重复属性值 | 进入观测缺口处理，活动事件转 `UNKNOWN`，不写通知明细。 |

`GetEventProperties` 的主题确认结果必须和正式订阅绑定保存。主题确认、订阅代次和持有节点改变时，旧订阅的任何状态型通知都拒绝。事件入口不接受操作员临时订阅产生的业务事件。

`Changed` 和 `Initialized` 的布尔值先按 XML Schema `whiteSpace=collapse` 处理。实现必须把制表、换行和回车折叠为空格，合并连续空格并去掉首尾空格，然后只接受小写 `true`、`false`、`1`、`0`。`Changed` 分别转为 `ACTIVE` 或 `INACTIVE`，`Initialized` 转为 `SNAPSHOT` 并携带当前布尔值。大写、其他文本、重复属性值和同一属性的多值输入均拒绝。`Deleted` 表示该属性已不可观测，按第 04 节处理，并以来源代次条件幂等，不伪造通知明细。未知主题、操作或非法状态不生成移动事件。

ONVIF 解析预算固定为每条通知最多 64 个 `Source` 项、64 个 `Key` 项、128 个诊断属性，单个名称或值最多 256 个 Unicode 字符，主题最多 8 段且总长度最多 512 个字符。超过预算时拒绝整条通知并记录 `OVERSIZE`，不截断、不落库、不改变来源状态。

### 通知的最小字段

| 字段 | 约束 |
| --- | --- |
| `signalId · protocol · deviceId` | 内部通知 ID、规范协议和平台设备 ID 均必有。规范协议固定为大写 `GB28181` 或 `ONVIF`，适配层可在旧分发入口继续使用小写值。服务端核验归属。 |
| `channelId · sourceKey` | 有可靠绑定时取通道。来源键区分视频源、规则与属性，无法解析时按第 05 节处理。 |
| `eventType · originalType` | 标准类型固定为 `motion.detected`。保留国标方式与类型组合或 ONVIF 完整主题。 |
| `signalType · active` | 触发、激活、恢复或快照。快照必须带布尔状态。观测中断是独立的采集状态输入。 |
| `occurredAt · receivedAt` | 内部通知时间可空。平台接收时间必有，重试不改首次接收时间。HTTP 线协议使用 `occurredTime`、`receivedTime` 的 Unix 毫秒。 |
| `sourceEventId · dedupKey` | 前者仅关联同一次移动，可空。后者标识一份通知的重传，采纳时必有。 |
| `attributes` | 按白名单保存诊断字段。禁止透传认证信息、原始报文或带凭据的地址。 |

国标业务组合按报文层级读取。仅看顶层数字 2、描述含“移动”或历史查询回复，均不能认定新触发。

国标默认去重策略为 `gb1`，需要合法且可信的 `AlarmTime` 才能构造永久去重键。`AlarmTime` 缺失、带歧义偏移或不满足可信时间判据时，在 `gb1` 策略下因缺少稳定永久去重依据，必须整条拒收并记录 `UNTRUSTED_DEVICE_TIME`。仅当来源在登记时显式固定为 `id1`（由上游适配器或网关提供不依赖 `AlarmTime`、跨重传不变且作用域明确的通知 ID）时，才可在方式与嵌套类型正确的前提下采纳触发，此时 `occurredTime` 为 `null`、`timeSource` 为 `RECEIVED`，并记录 `UNTRUSTED_DEVICE_TIME`。

`originalType` 使用固定规范文本。国标写作 `GB28181/Notify.Alarm;AlarmMethod=5;Info.AlarmType=2`，键名和分隔符固定，数值使用十进制文本。ONVIF 写作 `ONVIF/<namespace-uri>/<local-path>`，不保留 XML 前缀。`sourceKey` 用于公开区分同设备通道下的具体规则来源：ONVIF 固定写作第 14 节 `skey1` 规范化字节序列的 64 位小写十六进制 SHA-256 摘要；国标不区分规则子来源，固定为 `null`。上述文本的字节结果进入列表、详情、去重诊断和测试样例。

### 适配层输入和登记身份

协议适配层必须先把外部报文转换为内部 `DeviceSignal`。`DeviceSignal` 是本契约的输入对象，不是现有通用 `DeviceEvent` 的替代物。适配层必须提供以下不可省略的上下文。缺少服务端确认的字段时拒收，不能从客户端筛选条件、会话 ID、平台接收时间或随机值补造。

| 输入 | 必填条件 | 规范化结果 |
| --- | --- | --- |
| `siteId` | 由登记服务返回的固定站点身份 | 写入来源和事件快照。节点 ID 不得代替站点。 |
| `registrationId` | 每次设备登记换代生成的新身份 | 设备编号复用、端点换代、凭据换代或物理设备换代时必须变化。 |
| `channelRegistrationId` | 有 `channelId` 时必填，无通道时必须为空 | 与 `channelId` 同有同无，参与资源授权和来源指纹。 |
| `deviceId`、`channelId` | 设备必填，通道按来源能力可空 | 来自登记服务，不接受通知报文对平台归属的覆盖。 |
| `captureEpoch`、`subscriptionEpoch` | ONVIF 状态输入必填，国标触发可只提供 `captureEpoch` | 分别表示平台观测代次和订阅租约代次，不能互相替代。 |
| `receivedAt` | 所有输入必填 | 由平台接收入口首次生成。重试必须沿用第一次接收时刻。 |

登记服务至少需要提供 `resolveEventSource(deviceId, channelId, registrationId, channelRegistrationId)` 和 `currentSubscription(sourceId)` 两个只读能力。返回值必须包含站点、设备和通道登记身份、资源授权版本、设备时区、当前有效订阅代次、持有节点和来源状态。事件写入事务必须在锁定来源行后再次核对该版本，登记换代后旧会话不得继续写入。

GB28181 适配器必须从 `DeviceAlarmNotify` 的嵌套 `Info.AlarmType` 读取类型，同时核对 `AlarmMethod`。只有 `AlarmMethod=5` 且 `Info.AlarmType=2` 才能生成 V1 `TRIGGER`。现有旧告警适配继续独立处理原始通知，V1 适配不得修改旧告警的入账、确认、级联或 `alarm.new` 语义。

ONVIF 适配器必须能从原始 XML DOM 或等价的有序无损对象取得每一个主题段的命名空间 URI 和本地名、`PropertyOperation`、`Source` 的重复项列表、`Key` 的重复项列表以及属性值的重复项列表。使用只保留单值的 `Map`、去前缀短名、拉取次数或已解析的布尔值替代原始信息时，必须拒绝启用正式事件入口并记录 `LOSSLESS_INPUT_UNAVAILABLE`。临时实验订阅可以保留诊断，但不能写入三张 V1 表。

### 登记身份和资源授权输入

登记身份是事件资源授权的历史边界。不可变的 `siteId`、`registrationId`、`channelRegistrationId` 持久化在来源表 `tb_event_source_state`（创建后禁止修改），`tb_event` 经外键 `fk_ev_source` 绑定 `source_id` 并冗余保存 `site_id`、`device_id`、`channel_id` 快照；查询与 SSE 投递授权通过 `source_id` 关联回读不可变的历史登记身份。后续设备改名不改变登记身份，设备编号、通道编号、端点、凭据、站点或物理设备换代时必须生成新的登记身份和新的 `sourceId`。新登记不得继承旧登记的历史事件权限。

事件查询和事件 SSE 共用同一套授权判定。授权服务输入为用户会话代次、功能权限、事件来源保存的站点身份、设备登记身份和通道登记身份。它返回 `ALLOW` 或 `DENY`，不能返回部分字段或猜测一个近似来源。列表接口只统计 `ALLOW` 的事件，详情接口对 `DENY` 和不存在统一返回 404。事件 SSE 在每一帧发送前重新执行同一判定。

| 场景 | 授权结果 |
| --- | --- |
| 用户缺少 `Device:Device:Query` | 三个事件 HTTP 接口返回 HTTP 403 / 403。SSE 精确订阅 `event.created` 或 `event.updated` 时沿用既有开放建连边界（不阻断同连接上的 `device`/`live`/`alarm` 主题），所有事件帧在投递前全部丢弃；非法事件前缀（如 `event`、`event.*`）在建连时即返回 HTTP 403 / 403。 |
| 设备登记仍有效且用户有该登记的资源权限 | 允许查询和投递。 |
| 设备或通道删除，但历史登记授权仍可回读 | 事件继续可见，使用事件来源保存的历史登记身份。 |
| 设备编号被新登记复用 | 新登记不能访问旧登记事件，旧会话不能写入新来源。 |
| 订阅建立后用户撤权或会话失效 | 后续事件帧全部丢弃；会话撤销或过期时主动关闭并回收该 SSE 连接。 |

`siteId`、`registrationId` 和 `channelRegistrationId` 只允许登记服务生成或回读。HTTP 请求不得携带这些字段，协议报文也不得覆盖它们。若登记服务无法提供稳定站点身份或换代身份，V1 事件入口必须保持关闭并记录 `REGISTRATION_IDENTITY_UNAVAILABLE`。

## 03　统一事件记录

**DeviceEvent · 列表、详情和推送共同引用的事件**

每个事件有一个不可变的 `eventId`。列表和详情使用相同的核心字段。ID 均为不透明字符串。下表是 HTTP、SSE 回读和类型化 VO 的线字段，时间字段遵循 `MODEL-01`，使用 `*Time` 命名和 Unix 毫秒。存储列仍按第 09–17 节的 snake_case 和定宽 UTC 文本保存。下表中的可空字段在记录中显式返回 `null`，禁止用空串、0 或设备号填补未知值。

| 字段 | 类型与约束 |
| --- | --- |
| `eventId` | 字符串，平台生成。更新、重放和服务重启后保持不变。 |
| `eventType · eventName` | 字符串，固定为 `motion.detected` 和“移动侦测”。判断使用编码。 |
| `eventMode · status` | 枚举。`INSTANT` 只配 `OCCURRED`。`DURATION` 只配 `ACTIVE`、`ENDED` 或 `UNKNOWN`。 |
| `revision` | 正整数，初值 1。HTTP 和 SSE 传十进制字符串，按整数比较。 |
| `sourceType · protocol` | 来源固定为 `DEVICE`。协议为 `GB28181` 或 `ONVIF`。 |
| `deviceId · channelId` | 平台设备 ID 必有。通道 ID 可空，保留事件发生时确认的归属。 |
| `deviceName · channelName` | 字符串，可空。首次记录时保留名称快照，后续改名不重写历史。 |
| `sourceKey · originalType` | 来源键为不透明字符串，可空。原始类型必有，含义见第 02 节。 |
| `occurredTime · timeSource` | 发生或开始时间可空，Unix 毫秒。有值时来源为 `DEVICE`，为空时使用 `RECEIVED` 标明展示和检索回退。 |
| `receivedTime · updatedTime` | 平台首次接收时间、最后一次业务变更时间，均必有，Unix 毫秒。 |
| `lastObservedTime · endedTime` | 最后有效观测的设备时间、明确恢复的设备时间，均可空，Unix 毫秒。只有已结束事件才允许填写结束时间。 |
| `durationMs` | 持续事件在 `occurredTime` 和 `endedTime` 均有值且终点不早于起点时，固定按已向下截断的线毫秒差值 `endedTime - occurredTime` 返回非负 64 位整数毫秒（保证 `occurredTime + durationMs == endedTime`）。`ACTIVE`、`UNKNOWN`、缺少任一端点或时间不可信时返回 `null`。瞬时事件返回 `null`。 |
| `description · sourceLevel` | 原始描述、来源级别均为可空字符串。级别不等同于平台告警策略。 |

### 时间与展示

存储和内部对象使用第 14 节定义的定宽 UTC 纳秒文本。HTTP 和 SSE 回读使用 Unix 毫秒整数（`int64`），纳秒向下截断后只用于输出，不能把截断值写回存储。`durationMs` 固定按截断后的 `endedTime - occurredTime` 计算，避免与客户端可见起止时间产生 1 毫秒舍入偏差。源时间缺少偏移时，仅按已确认的设备时区转换。无法消除歧义时保留空值，不采用服务器默认时区猜测。

检索时刻在存储层取 `search_at = COALESCE(occurred_at, received_at)`（全精度纳秒），在 HTTP 响应中对应截断后的 `occurredTime` 或 `receivedTime`。服务器计算 `durationMs`，客户端不得把当前时间减去 `occurredTime` 作为已结束时长。位置、区划、证据及扩展属性不进入 V1 核心响应。

## 04　状态如何变化

**先判断是否为同一来源、是否重传、能否确定先后，再按下表处理。**

| 当前情形 | 新输入 | 平台结果 |
| --- | --- | --- |
| 有效国标触发 | `TRIGGER` | 每份可区分的新触发各建一条 `INSTANT / OCCURRED`。没有结束状态迁移。 |
| 初次订阅或同步 | `SNAPSHOT` | 仅更新来源状态基线，不新增事件、不补起止时间。快照不能结束活动记录。 |
| 尚无活动事件 | 明确的新 `ACTIVE` | 创建 `DURATION / ACTIVE`，版本为 1。已知基线为真时，重复真值不算新激活。 |
| 同源已有活动事件 | 更新的 `ACTIVE` | 复用原 ID。有效观测时间推进才更新 `lastObservedTime`，版本加 1。 |
| 同源已有活动事件 | 可配对的 `INACTIVE` | 同一 ID 转 `ENDED`，版本加 1。可信恢复时间同时写入最后观测与结束时间。 |
| 尚无活动事件 | `INACTIVE` | 仅更新来源基线和先后依据。不凭空创建一条已结束事件。 |
| 活动事件失去连续观测 | 设备离线、属性删除、订阅失效或确认存在采集缺口 | 原 ID 转 `UNKNOWN`，版本加 1，结束时间保持空。 |
| 观测恢复 | 重新订阅、同步或收到新变化 | 先同步基线。无法证明跨间断属于同一次移动时，旧记录保留 `UNKNOWN`，下一次明确激活另建 ID。 |
| 事件已结束 | 重传、旧激活或新的独立激活 | 旧记录保持终态。只为新的独立激活创建另一条记录。 |

### 重连的判断边界

同一设备、通道和规则只能证明来源相同。跨中断复用旧 ID 还需要设备提供可验证的同次事件标识和可靠顺序。满足时，新的明确激活或恢复可将 `UNKNOWN` 转为 `ACTIVE` 或 `ENDED`。仅凭快照不作此转换。

每次确认观测中断时，平台递增持久化的 `capture_epoch` 并创建新的有效 `subscriptionEpoch`。`subscriptionEpoch` 必须由订阅登记服务跨节点保存，旧代次在收到任何状态型通知时拒绝。重连后的第一份 `SNAPSHOT` 可以在新代次建立 `LIVE` 基线并保存新的序号作用域，不能结束旧事件，也不能凭真值快照续接旧事件。没有快照时，新代次的第一份明确 `ACTIVE` 可以创建新事件，旧 `UNKNOWN` 保持原状。只有同次标识和带复位边界的跨中断序号同时成立时，才允许续接旧事件。

状态型通知先按 `sourceEventId` 对应的 `correlation_key` 查找事件。恢复消息不得只按 `active_slot=1` 选择目标。当 `UNKNOWN` 事件 A 和新活动事件 B 在同一 `source_id` 下并存时：

- 命中 A 的 `INACTIVE` 以 **事件 A 自身保存的 `(last_sequence, sequence_scope, last_order_at)`** 配合跨中断复位安全序号判序（不被 B 推进后的来源水位阻断）；通过后将 A 更新为 `ENDED` 并写入 `tb_event_signal`（`outcome = UPDATED`），同时 **保持 `tb_event_source_state.baseline_active = 1` 与 B 的 `ACTIVE` 状态不变**，且不回退来源顺序水位。
- 命中 A 的 `ACTIVE` 与 B 同时活动时，拒绝将 A 改为活动并记录 `MULTIPLE_ACTIVE`，不得修改 A、B 或来源状态，不写 `tb_event_signal`。
- 没有唯一匹配事件的恢复仅在当前来源无冲突活动事件时更新来源基线并记录 `UNMATCHED_RECOVERY`。

同步状态与活动记录冲突，且已确认漏掉状态变化时，把旧记录转为 `UNKNOWN`。单次空拉取、某个操作员关闭页面或单个会话退出，均不足以认定整个来源失联。

每次公开字段有效变化只增加一个版本并刷新 `updatedTime`，包括从未知状态续接。重传、过时通知或仅同步基线不改变记录。

### 计数示例

同一规则依次收到激活、同报文重传、更新时刻的持续激活、明确恢复。列表始终只有一条记录，版本依次为 **1 → 1 → 2 → 3**。首次创建产生一次提醒，其后只有两次有效更新。重传和只有内部序号变化的 `OBSERVED` 均使用当前版本，不发布 `event.updated`。

## 05　如何避免重复和误关联

**通知去重和事件关联分别判断。前者决定是否处理，后者决定更新哪条记录。**

### 1　先确认来源

平台按站点、登记设备、协议、通道或已验证设备范围、标准类型及具体来源区分事件。ONVIF 还要保留主题、`Source` 和 `Key` 的区别，纳入视频源、规则等有效标识。不同操作员的订阅不能把同一来源拆成多份。

来源身份只允许使用稳定字段。规则名称、视频源令牌、通道登记身份、属性名称、规范主题 URI 和已经确认的 `Source`、`Key` 名称和值进入 `source_identity`。`Zone`、活动细节、算法输出和其他会随通知变化的值只进入 `attributes_text`，不能进入 `source_fingerprint`。来源身份中的 URL、用户名、密码、token、地址凭据和原始路径一律拒收，不做可逆脱敏。摘要和诊断只使用固定白名单值。

接收上下文区分订阅代次 `subscriptionEpoch`、可用的源端序号 `sourceSequence` 和原始通知 ID `sourceNotificationId`。序号只在其可信范围内比较。缺少的来源字段不自行编造。

通道缺失时，若仍能唯一确定设备级来源，可作为设备级事件。若多条规则都有可能匹配，保留脱敏诊断，不能随意选一条合并或结束。登记漂移、来源归属失效时拒绝旧会话继续写入。

### 2　再识别重传

| 来源 | 去重依据 |
| --- | --- |
| 国标 | 在来源创建时固定 `dedup_strategy` 为 `gb1`（默认）或 `id1`（仅当上游网关/适配器能提供不依赖 `AlarmTime`、跨重传不变的通知 ID）。`gb1` 在来源范围内组合报文设备编码、规范 SN、方式 5、嵌套类型 2 与规范可信 `AlarmTime`。SN 可复用，不能单独充当永久事件 ID。 |
| ONVIF | 在来源创建时固定并持久化 `dedup_strategy` 为 `id1`、`on1-seq` 或 `on1-time` 之一。`on1-seq` 组合属性操作、规范布尔值与可靠源序号；`on1-time` 组合属性操作、规范布尔值与可信源时间。等价时刻、布尔写法与字段顺序均不影响判断。 |
| 两者共用 | `dedup_strategy` 持久化在 `tb_event_source_state.dedup_strategy`，在整个来源生命周期内不可修改，跨重启与多节点保持一致。一次移动的关联 ID（`sourceEventId`）可能贯穿多次更新，不可直接当作通知 ID。平台接收时间、会话 ID 和随机生成的 `signalId` 不参与去重。 |

同一通知重放不新增记录、不增加版本、不再次发布业务变更。不同国标触发即使只隔一秒，只要能明确区分就各自记录。来源创建时固定的 `dedup_strategy` 在整个来源生命周期内不得改变，禁止按单包字段有无在 `id1`、`on1-seq`、`on1-time` 或 `gb1` 间动态回退；首包或后续包缺少既定策略要求的字段时一律拒收。没有足够依据区分重传与新触发时，只记诊断，不按固定秒数猜测。

### 3　最后判断先后并提交

状态型通知先排除过期订阅代次，再按同源可靠序号或可信发生时间判断先后。即使恢复时没有活动事件，也保留最新顺序，防止更早的激活重开事件。同一时刻出现相反状态且无可靠次序，后到消息不反转状态。无法确认状态先后时只记诊断。无源时间但有可信顺序时允许改变状态，缺失的起止时间仍为空。

去重结果、来源顺序和事件变更一起生效。并发重复写入只允许一次生效，失败可重试，回滚不推送。提交后再通知，投递失败不能回滚事件。事件入口不再次调用已经成功的旧告警写入。旧告警和新事件各自使用独立的幂等边界，任何一边失败都不得让另一边重复入账。V1 不承诺平台替上游保存提交前的原始通知，适配层只有在能保留原始通知和首次接收时刻时才可重试。

## 06　查询与实时通知

**V1 线协议 · Apifox 必须按本节建立同版快照**

### 只读查询

| 方法和服务端路径 | 约定 |
| --- | --- |
| `POST /api/v1/events/page` | `Content-Type: application/json`。返回 `items`、`total`、`page`、`size`。每项为第 03 节线字段。无匹配时列表为空、总数为 0。超出末页时列表为空，保留授权匹配总数。 |
| `GET /api/v1/events/{eventId}` | 根据一个不透明 ID 回读当前版本。仅返回有权查看的事件。 |
| `GET /api/v1/events/types` | 返回一个 `items` 数组。V1 只含移动侦测的 `eventType`、`eventName` 和 `modes`，两种模式都可用。 |

分页请求是 JSON 对象。`page` 为 `1–100000` 的 32 位正整数，默认 1。`size` 为 `1–100` 的 32 位整数，默认 20。可选筛选为 `deviceId`、`channelId`、`protocol`、`eventType`、`eventMode`、`status`、`from`、`to`；`deviceId` 和 `channelId` 长度 1–64 且禁止纯空白。`from` 和 `to` 是不带小数的有符号 64 位 Unix 毫秒整数（`int64`），合法范围固定为 `[-62135596800000, 253402300799999]`（对应 `0001-01-01T00:00:00.000Z` 至 `9999-12-31T23:59:59.999Z`，与存储时刻 4 位年份一致），含起点、不含终点，单侧缺省则该侧不限。各条件取交集，省略代表不限，通道筛选须带设备。拒绝空串、纯空白、显式 `null`、未知字段、非法分页值、未知枚举和无效或越界时间范围。

成功响应统一为 `AjaxResult`，形状固定为 `{"code":0,"msg":"操作成功","data":...}`。列表 `data` 为 `{"items":[],"total":0,"page":1,"size":20}`。事件时间字段使用 `occurredTime`、`receivedTime`、`updatedTime`、`lastObservedTime`、`endedTime`，值为有符号 64 位 Unix 毫秒整数（`int64`）或 `null`。`revision` 为十进制字符串，`durationMs` 为非负 64 位整数（`int64`，按 `endedTime - occurredTime` 计算）或 `null`。其他字段按第 03 节的类型和空值规则序列化，禁止省略已定义的可空字段。

类型接口成功响应固定为 `{"code":0,"msg":"操作成功","data":{"items":[{"eventType":"motion.detected","eventName":"移动侦测","modes":["INSTANT","DURATION"]}]}}`。事件列表和详情的字段集合必须一致，详情不得增加内部来源、授权、去重或诊断字段。

按存储层全精度纳秒 `search_at = COALESCE(occurred_at, received_at)` 过滤与排序，即先按内部纳秒检索时刻降序，再按 `eventId` 字典序降序。HTTP 响应输出向下截断后的毫秒整数；当两条事件落在同一毫秒但内部纳秒不同时，列表顺序以内部纳秒为准（因此同毫秒项的 `eventId` 不一定严格降序）。一次请求只保证该请求内的排序和授权总数一致。页面更新或授权变化可能使后续页发生重复或漏项，客户端必须按 `eventId` 去重。V1 不承诺跨请求快照，后续若需要稳定翻页另行发布游标契约。

### 权限与失败

三个 HTTP 接口固定使用 `Authorization: Bearer <token>`，实现时须加入 `JwtAuthInterceptor` 的 Bearer-only 路径分支（与 `/api/v1/onvif/**`、`/api/v1/device-exports/**`、`/api/v1/recording-archives/**` 同轨）；查询参数 `token` 和请求体 `token` 不适用于这三个接口。功能权限复用现有 `Device:Device:Query`，资源范围依据事件经 `source_id` 关联的不可变 `tb_event_source_state.(site_id, registration_id, channel_registration_id)` 和设备通道授权计算。新登记不会继承旧登记的权限，旧事件按其来源登记身份授权。设备或通道删除不会删除历史事件，是否可见由历史登记授权结果决定。

三个新增事件 HTTP 接口的错误映射如下（未登录 401 与无权限 403 复用 `JwtAuthInterceptor` 既有契约；参数绑定、显式 `null`、404 与 500 须由事件控制器自身的 `@ExceptionHandler` 独立转换，遵循 `RecordingArchiveController` 模式，禁止改动 `GlobalExceptionHandler` 对既有旧路由的默认行为以守住 API-01）：

- 参数绑定、显式 `null`、未知字段、未知查询参数（含 `get` 与 `types`）、非法枚举、非法分页和无效或越界时间范围返回 **HTTP 400、业务码 `600001`**。
- 未登录、缺少 Bearer、Bearer 格式错误或令牌无效返回 **HTTP 401、业务码 `401`**（与现网 `JwtAuthInterceptor` 及共享契约中全部 Bearer 接口保持一致）。
- 功能权限（`Device:Device:Query`）或资源范围不足返回 **HTTP 403、业务码 `403`**。
- 详情不存在或超出数据权限统一返回 **HTTP 404、业务码 `404`**。
- 未预期异常返回 **HTTP 500、业务码 `500`**。

失败均只包含 `code` 和 `msg`，不得返回 `data` 字段或业务数据。该映射仅适用于新增事件接口，旧接口保持原有行为。

### 实时通知

`GET /api/v1/stream/events` 保留既有 `device`、`live`、`alarm` 默认主题、`ping` 心跳、查询参数 `token` 鉴权（未登录返回 HTTP `401`、业务码 `600106` 且强制 `Content-Type: application/json`，保持与现网 `SseController` 和 #499 一致；亦可兼容携带 `Authorization: Bearer`）和长连接行为。事件主题只允许精确订阅 `event.created`、`event.updated`。请求包含 `event`、`event.*`、`event.created.*` 等前缀（含与既有主题混写如 `topics=device,event`）时，在建连阶段整体拒绝并返回 **HTTP 403、业务码 `403`、强制 `Content-Type: application/json`**（即使请求头仅接受 `text/event-stream`），不授予事件主题访问权。该前缀校验仅作用于保留命名空间 `event`，其他既有非 `event` 主题继续沿用现网开放订阅规则（API-01）。

相比现网 `SseController` / `SseEventBus`，事件 SSE 实施时必须补齐以下增量能力（不破坏既有主题）：

1. 响应显式输出 `Content-Type: text/event-stream;charset=UTF-8`、`Cache-Control: no-store`、`X-Accel-Buffering: no`（现网 `SseController` 当前尚未显式设置后两项响应头，须在实施时补齐）。
2. `SseEvent` 增加可选 `id` 字段，`LocalSseEventBus` 与 `RedisBackedSseEventBus` 对 `event.created`/`event.updated` 帧输出 `id: <eventId>:<revision>`（既有主题继续省略 `id`）。
3. `SseSubscriptionContext` 增加保存 JWT 会话标识 `sid` 与过期时间（来自 `JwtUtils.Session`），事件帧投递前重新核验会话未注销且未过期、`Device:Device:Query` 及历史登记资源权限；会话注销或过期时主动关闭并移除对应 `SseEmitter`（现网总线尚无主动断连回收机制，须在实施时补齐）。

事件帧固定为 SSE 原生格式。创建通知使用 `event: event.created`，更新通知使用 `event: event.updated`，`id` 为 `<eventId>:<revision>`，`data` 为单行 JSON `{"eventId":"...","eventType":"motion.detected","revision":"3"}`。`revision` 仍按整数比较。保留现有 `ping` 心跳帧（`event: ping` 加空 `data:` 行，与 W3C EventSource 规范及现网 `SseEmitter.event().name("ping").data("")` 一致），不为 ping 设置业务数据。事件提交完成后才发送，回滚不能发送。实现必须使用事务 `afterCommit` 或等价的提交后钩子，禁止在事务提交前直接发布。

用户缺少 `Device:Device:Query` 但精确订阅 `event.created`/`event.updated` 时，建连遵循既有开放边界（避免阻断同连接上的 `device`/`live`/`alarm` 主题），但每帧投递前的动态授权会丢弃全部事件帧。事件 SSE 不提供历史重放，客户端连接建立、重连、收到跳版或主动检测到缺口时都必须回读列表和详情。`Last-Event-ID` 只用于诊断和客户端记录，不触发服务端补发。投递失败不回滚事件，也不生成回执。

跨节点投递要求 `sse.type=redis` 并通过启动门禁确认 Redis 模式。多节点部署启用事件功能而仍使用 `local` 时必须阻断或明确只允许单节点。Redis Pub/Sub 丢失的消息由客户端回读恢复，平台不宣称必达。

### HTTP 请求与响应样例

以下样例是正式契约样例。字段顺序只为阅读方便，客户端按字段名读取。请求体只允许表中字段，未知字段、显式 `null`、空串、纯空白和错误 JSON 类型均返回 `400 / 600001`，不会产生查询副作用。

#### `POST /api/v1/events/page`

请求头必须包含 `Authorization: Bearer <token>` 和 `Content-Type: application/json`。查询参数 `token`、请求体中的 `token` 和客户端提交的资源范围字段均无效（缺少有效 Bearer 时返回 `401 / 401`）。

```json
{
  "page": 1,
  "size": 20,
  "deviceId": "34020000001320000011",
  "channelId": "34020000001320000001",
  "protocol": "ONVIF",
  "eventType": "motion.detected",
  "eventMode": "DURATION",
  "status": "ENDED",
  "from": 1767258000000,
  "to": 1767258012000
}
```

所有字段均可省略（空对象 `{}` 合法；空正文返回 `400 / 600001`）。省略 `page` 使用 1，省略 `size` 使用 20。`channelId` 出现时必须同时出现 `deviceId`。`from` 和 `to` 是 `[-62135596800000, 253402300799999]` 范围内的 64 位毫秒整数，过滤范围为 `[from,to)`。`from` 等于或晚于 `to` 时拒绝。事件模式和状态的取值分别为 `INSTANT`、`DURATION` 以及 `OCCURRED`、`ACTIVE`、`ENDED`、`UNKNOWN`。

成功响应必须包含完整的可空字段。`items` 为空时仍返回数组，超出末页时 `items` 为空而 `total` 保留授权匹配总数。下例中 `sourceKey` 对应 ONVIF `RuleEngine/CellMotionDetector/Motion`、`Source=[["Rule","MyMotionDetectorRule"],["VideoSourceConfigurationToken","VSC_1"]]`、`Key=[]`、`propertyName="IsMotion"` 按第 14 节 `skey1` 编码计算的 SHA-256。

```json
{
  "code": 0,
  "msg": "操作成功",
  "data": {
    "items": [
      {
        "eventId": "6f5a0e2b49d246a0b6ebf5f8899b3a11",
        "eventType": "motion.detected",
        "eventName": "移动侦测",
        "eventMode": "DURATION",
        "status": "ENDED",
        "revision": "3",
        "sourceType": "DEVICE",
        "protocol": "ONVIF",
        "deviceId": "34020000001320000011",
        "channelId": "34020000001320000001",
        "deviceName": "门口摄像机",
        "channelName": "主码流",
        "sourceKey": "3f497f295c1720f7ef33210db5bba8fd8ce1a124ac287a7c04f2c92051ffbb39",
        "originalType": "ONVIF/http://www.onvif.org/ver10/topics/RuleEngine/CellMotionDetector/Motion",
        "occurredTime": 1767258003000,
        "timeSource": "DEVICE",
        "receivedTime": 1767258003050,
        "updatedTime": 1767258009000,
        "lastObservedTime": 1767258009000,
        "endedTime": 1767258009000,
        "durationMs": 6000,
        "description": null,
        "sourceLevel": null
      }
    ],
    "total": 1,
    "page": 1,
    "size": 20
  }
}
```

#### `GET /api/v1/events/{eventId}`

路径变量是平台生成的不透明 ID（1–64 字符）。不接受任何查询参数，携带未知查询参数返回 `400 / 600001`。详情响应中的字段集合必须与列表项完全相同，不能增加来源身份、登记身份、去重键、诊断或授权字段。事件不存在和事件超出当前资源权限都返回 `404 / 404`，不透露是哪一种情况。路径 `/api/v1/events/types` 由静态字面路由优先匹配。

#### `GET /api/v1/events/types`

该接口不接受筛选参数，携带任意查询参数返回 `400 / 600001`。响应固定为以下结构，`modes` 数组顺序固定为 `INSTANT`、`DURATION`。

```json
{
  "code": 0,
  "msg": "操作成功",
  "data": {
    "items": [
      {
        "eventType": "motion.detected",
        "eventName": "移动侦测",
        "modes": ["INSTANT", "DURATION"]
      }
    ]
  }
}
```

#### 失败响应

| 条件 | HTTP | `code` | 响应体 |
| --- | ---: | ---: | --- |
| 请求绑定、显式 `null`、未知字段/查询参数、非法枚举、非法分页或无效/越界时间范围 | 400 | 600001 | `{"code":600001,"msg":"请求参数无效"}` |
| 缺少 Bearer、Bearer 格式错误或令牌无效（含仅在 query/body 传 token） | 401 | 401 | `{"code":401,"msg":"未登录或 token 已过期"}` |
| 缺少 `Device:Device:Query` 或资源范围不足 | 403 | 403 | `{"code":403,"msg":"无权限执行此操作"}` |
| 详情不存在或越权 | 404 | 404 | `{"code":404,"msg":"事件不存在"}` |
| 未预期异常 | 500 | 500 | `{"code":500,"msg":"操作失败"}` |

错误消息可以本地化，但业务码、HTTP 状态和不得带 `data` 的规则不可改变。错误响应不得包含事件字段或资源存在性线索。SSE 端点 `/api/v1/stream/events` 的未登录响应继续沿用既有的 HTTP `401 / 600106`（`{"code":600106,"msg":"请先登录"}`）。

#### Apifox 操作定义

Apifox 在 Voglander 项目 `6629203` 的分支 `6336767`、模块 `5669278`、目录 `102494920` 维护以下三个 HTTP endpoint 及 17 条正式高级 Mock（均禁用 Mock.js 与模板，通过请求头 `X-Voglander-Scenario` 精确匹配场景键）。`operationId`、路径和方法固定，生成的模型可以使用其他内部名称，但不得改变线字段。

| operationId | 方法与路径 | Endpoint ID | 正式场景键（`X-Voglander-Scenario`）与 Apifox Mock ID |
| --- | --- | ---: | --- |
| `device-event.v1.page` | `POST /api/v1/events/page` | `552102476` | `device-event.v1.page.success` (`17931968`)、`device-event.v1.page.empty` (`17931970`)、`device-event.v1.page.invalid` (`17931975`)、`device-event.v1.page.unauthorized` (`17931981`)、`device-event.v1.page.forbidden` (`17931986`)、`device-event.v1.page.error` (`17931991`) |
| `device-event.v1.get` | `GET /api/v1/events/{eventId}` | `552102619` | `device-event.v1.get.success` (`17931994`)、`device-event.v1.get.invalid` (`17931999`)、`device-event.v1.get.unauthorized` (`17932000`)、`device-event.v1.get.forbidden` (`17932005`)、`device-event.v1.get.notFound` (`17932006`)、`device-event.v1.get.error` (`17932007`) |
| `device-event.v1.types` | `GET /api/v1/events/types` | `552102655` | `device-event.v1.types.success` (`17932008`)、`device-event.v1.types.invalid` (`17932009`)、`device-event.v1.types.unauthorized` (`17932010`)、`device-event.v1.types.forbidden` (`17932011`)、`device-event.v1.types.error` (`17932012`) |

每个 endpoint 均已声明 200、400、401、403、500（`get` 另含 404）的完整 JSON Schema（严格符合 OpenAPI 3.0.1，不使用 `const`，全部毫秒字段显式标注 `format: int64`，错误 schema 锁定业务码枚举）、对应 `responseExamples` 以及上表 17 条正式高级 Mock。`page` 声明了完整请求 JSON schema，`get` 声明了 `eventId` 路径参数，`types` 和 `get` 均拒绝未知查询参数。正式样例均将 `null` 显式写入可空字段。

### SSE 订阅和帧样例

事件主题只能逐项订阅 `event.created` 或 `event.updated`。`event`、`event.*`、`event.created.*` 及与其他主题混写（如 `device,event`）均在建连阶段按 `403 / 403`（`Content-Type: application/json`）拒绝。默认主题仍为 `device,live,alarm`，既有主题的查询令牌、连接生命周期和主题匹配规则保持现有契约。事件主题不会扩大既有 open-topic 认证边界，但每次投递都必须执行第 06 节规定的动态会话与资源授权。

创建、更新和心跳帧必须严格写成以下格式。`id` 的两个部分分别是事件 ID 和十进制 revision，中间只有一个冒号。`data` 不得带时间、来源、授权或诊断字段。`ping` 帧携带空 `data:` 行，确保浏览器 `EventSource` 正常派发且与现网 `SseEventBus` 一致。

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

`Last-Event-ID` 只写入诊断上下文，不用于服务端补发。连接建立、重连、revision 跳跃和客户端检测到缺口时，客户端必须调用列表和详情接口回读。服务端不得因为重连自动重放事件，也不得把 Pub/Sub 的丢失消息伪装成已投递。

事件帧投递前必须经 `source_id` 重新读取事件来源的历史登记身份，并校验连接会话代次（`sid` 未注销且未过期）、用户功能权限、站点权限、设备登记身份和通道登记身份。撤权发生在事务提交后而投递前时，帧必须被丢弃；会话已注销或过期时主动关闭并回收对应 `SseEmitter`。投递失败只回收连接或记录指标，不能回滚事件事务。

## 07　验收场景 · 事件与计数

**以下均为预期结果，未执行。使用合成通知，在同一可控时钟下逐步回读。HTTP 断言使用 Unix 毫秒线字段，数据库断言使用第 14 节的定宽 UTC 文本。**

使用已登记且获授权的设备。除连续步骤外，每组从空列表开始。每步核对事件 ID、总数、模式、状态、版本和时间。提交成功时检查发布的逻辑变更次数，客户端重复投递按第 06 节处理。

| 编号 | 输入与操作 | 断言 |
| --- | --- | --- |
| E01 | 国标主动通知，方式 5、类型 2，设备时间早于接收时间 | 1 条 `INSTANT / OCCURRED`，版本 1，保留两种时间，结束时间为空。 |
| E02 | 接 E01，原报文重发，再并发提交相同通知 | 仍为原 ID 和版本，创建提醒共 1 次。 |
| E03 | 改为方式 2、类型 2，或仅有报警描述、缺失 Info、历史查询回复 | 新增 0 条移动事件，原告警逻辑照常处理。 |
| E04 | ONVIF 两种完整主题分别给出有效的真值变化 | 各自创建 `DURATION / ACTIVE`，来源可区分。 |
| E05 | 激活后重放等价时间与布尔值，再发更晚的真值变化 | 仅 1 条。重放不变，后续有效观测推进至版本 2。 |
| E06 | 对 E05 同一来源发出明确且更新的假值变化 | 原 ID、版本 3、`ENDED`，结束时间为设备恢复时间，`durationMs` 为可信起止时间之差。 |
| E07 | 接 E06，明确恢复后再次激活 | 旧 ID 保持结束，新 ID 版本 1，合计 2 条。 |
| E08 | 初始化为真，重新同步真，随后变假。另测初始假再变真 | 第一组 0 条，不补造开始。第二组仅真实变化新建 1 条。 |
| E09 | 活动中空拉取一次，再确认来源离线 | 空拉取无变化，离线后原记录转 `UNKNOWN`，没有结束时间，`durationMs` 为 `null`。 |
| E10 | 首次真值变化，设备时间不可解析，有可靠通知标识和顺序 | `occurredTime` 为 `null`，`timeSource` 为 `RECEIVED`，`durationMs` 为 `null`。无可靠次序的恢复不能关闭活动记录。 |
| E11 | 重启后重放已提交的触发与已结束事件的旧激活 | 总数、ID、终态和版本不变，无重复发布。 |
| E12 | 改变设备、通道、规则或协议，逐个触发。另发无法定位规则的恢复 | 不同来源独立记账。模糊恢复不结束任何候选记录。 |

## 08　验收场景 · 边界与兼容

**同一套场景验证读权限、状态保护、重试与既有告警兼容。**

| 编号 | 输入与操作 | 断言 |
| --- | --- | --- |
| E13 | 未登录、无功能权限、部分通道权限、订阅后撤权 | 区分 401、403。部分通道权看不到设备级事件，列表及总数一致。越界与不存在同为 404，撤权后无推送。 |
| E14 | 旧激活 A 断线，重连同步假，新激活 B，旧代次的恢复迟到 | A 保持未知，B 仍进行中。旧消息不改变 B 的版本。 |
| E15 | 同源告警先确认后结束事件。另测事件结束时告警尚未确认 | 确认不改事件。事件结束不写确认。原查询、确认、推送和国标级联语义保持。 |
| E16 | 1 秒内两条可区分的国标触发，另重放第一条 | 2 条瞬时事件，无合并窗口，无结束时间。 |
| E17 | 先到恢复，后到更早的激活。另测属性删除、非法布尔值 | 旧激活不重开。删除使对应活动记录转未知。非法值不生成状态变化。 |
| E18 | 提交失败后重试，成功后模拟通知丢失及重复投递 | 失败无变更提醒。重试成功只产生一条记录。重连回读可恢复当前版本。 |
| E19 | 分页同一时刻多条，分别命中起点和终点，再试空列表、末页之后、非法筛选、类型和详情查询 | 稳定排序，含起不含止。超末页保留总数，非法筛选拒绝。类型唯一，详情与列表同版一致。 |
| E20 | 活动中断线，重连同步真，再收到较新的明确恢复。分别有、无可信同次标识 | 快照不重计。有证明时旧 ID 结束，只有相同规则时仍未知。两组均不新建。 |
| E21 | 使用缺少字段、显式 `null`、未知字段/查询参数、错误类型、错误分页、错误/越界时间范围和未知枚举的 HTTP 请求 | 分别返回 HTTP 400 / 600001，响应只有 `code`、`msg`，不产生写入。Bearer 以外的 token 位置返回 HTTP 401 / 401。 |
| E22 | 发送不同 XML 前缀、未绑定 URI、非法 `PropertyOperation`、大写布尔值、空白布尔值和多值属性 | 已确认 URI 的前缀等价。未确认 URI、非法操作、大写值和多值输入拒收并只写脱敏诊断，不改变来源和事件。首尾空白按 XML Schema 规则折叠后再判断。 |
| E23 | 发送动态 `Zone`、重复 `Source/Key`、超出项数、超长值和凭据 URL | 稳定身份字段决定同一来源。动态值只进入白名单诊断。重复项按规范排序保留，超预算或凭据值拒收，不截断、不创建新来源。 |
| E24 | 首包缺少既定 `dedup_strategy` 所需字段，重传补齐字段；清理前后发送同键不同事实 | 来源既定 `dedup_strategy` 持久化在 `tb_event_source_state`，缺字段直接拒收、不动态回退。清理前记录 `DEDUP_FACT_CONFLICT`，清理后只保证同键幂等，不重复创建事件。 |
| E25 | 断线后使用新 `subscriptionEpoch`、新序号作用域发送假快照、真快照和明确激活 | 第一份快照建立新基线。旧代次输入拒收。无同次标识和复位安全序号时旧 `UNKNOWN` 不续接，新明确激活可以建立新事件。 |
| E26 | A 已 `UNKNOWN`，B 已 `ACTIVE`，发送带 A 关联标识的恢复和激活 | A 的明确恢复按 A 自身顺序水位核验并仅更新 A 为 `ENDED`，同时保持 B 仍为 `ACTIVE` 且 `tb_event_source_state.baseline_active = 1`。A 的激活与 B 冲突时记录 `MULTIPLE_ACTIVE`，A、B 与来源状态均不变。 |
| E27 | 改名、改节点、同号换设备、同号换通道后查询旧事件并发送旧会话通知 | 新登记创建新来源身份。旧会话拒写。旧事件按旧登记授权，新登记不能继承旧历史权限。 |
| E28 | 事务提交前回滚、提交后投递失败、进程在队列等待和提交后崩溃 | 回滚不产生事件或 SSE。提交后投递失败不回滚，重连回读可恢复。无法保留的提交前输入由上游重发，平台不虚报成功。 |
| E29 | 同一来源并发首建、同键提交、活动更新和恢复 | 每个来源行按条件更新或唯一冲突回读。冲突重试上限为 3 次，遇 SQLite `BUSY`、死锁或序列化失败只重试当前事务。超过上限返回可重试失败，不发布提醒。 |
| E30 | 多节点开启事件 SSE，分别使用 `local` 和 `redis` 模式 | 多节点使用 `local` 被启动门禁阻断或明确拒绝事件功能。Redis 模式按会话和资源权限投递，Pub/Sub 丢失由回读恢复。 |

### 实施前要核对的差异

- **国标（`Sip-Proxy` / `gb28181-server` 1.8.10）**　① 按报文嵌套字段核对 `Info.AlarmType`，当前告警处理的顶层字段和平台当前时间不能直接作为移动侦测识别与发生时间依据；② `1.8.10` 的 `AlarmNotifyMessageHandler` 发布 `ServerNotifyEvent` 时仅传 XML `<DeviceID>` 而丢弃了 SIP 注册设备号 `deviceSession.getUserId()`，NVR 子通道告警需由适配器结合唯一归属查询消歧（归属不唯一时拒收）或待上游保留 SIP 设备号；③ `gb28181-common` `1.8.10` 的 `DeviceAlarmNotify` 未绑定 `<AlarmDescription>`，升级前国标事件 `description` 固定为 `null`。
- **ONVIF（`Onvif-Proxy`）**　现网锁定的 `0.1.2` 与上游已发布的 `0.1.4`（`EventClient.pullDetailed`）**均不满足第 02 节无损输入门禁**：`0.1.4` 的 `DetailedNotification` 仍以 `Map<String,String>` 存储 `Source`/`Key`/`Data`（会覆盖同名重复 `SimpleItem`）、`Xml.elements(..., 64)` 会静默截断超出 64 项而非拒收 `OVERSIZE`、`topic` 仅取纯文本丢失 XML 命名空间 URI，且客户端未实现 `GetEventProperties`。正式 ONVIF 事件采集必须等待 `Onvif-Proxy` 新版本提供无损有序对拉取与 `GetEventProperties` 后方可启用；在此之前正式入口保持关闭并记录 `LOSSLESS_INPUT_UNAVAILABLE`。旧告警仅接收激活，事件入口须独立保留恢复信号。
- **推送（SSE）**　现有通用主题匹配不能证明设备读取权限；现网 `SseController` 尚未输出 `Cache-Control: no-store` / `X-Accel-Buffering: no`，`SseEvent` 尚无 `id` 字段，`SseSubscriptionContext` 尚无 `sid` 与会话撤销主动断连机制。实施时须补齐上述增量并分别核实本地、跨节点和订阅后撤权路径。

国标方式和嵌套类型见 [GB/T 28181-2022 报警通知](https://github.com/lunasaw/Sip-Proxy/blob/08928b866319ee299ac48517d44ce7e8960f2533/doc/protocol/2022/GBT-28181-2022.md#L4272-L4311)。ONVIF 属性操作见 [Core 26.06 § 9.4.1–9.4.2](https://www.onvif.org/specs/core/ONVIF-Core-Specification.pdf#page=98)。两个移动侦测主题分别见 [Analytics 19.12 附录 B](https://www.onvif.org/specs/srv/analytics/ONVIF-Analytics-Service-Spec-v1912.pdf#page=47)和 [Imaging 22.06 § 5.5.2](https://www.onvif.org/specs/srv/img/ONVIF-Imaging-Service-Spec.pdf#page=14)。

## 09　存储契约与建表入口

**重构基线 · 三张表 · 三种数据库**　按全新事件域设计。第 01–08 节的业务规则保持不变。三份脚本任选与目标数据库一致的一份，均只创建事件域对象。

| 表 | 一行的含义 | 保留与关联 |
| --- | --- | --- |
| `tb_event_source_state` | 一个已核实的设备来源 | 长期保留不可变登记身份、去重策略、基线及顺序。允许尚未产生事件。 |
| `tb_event` | 一次平台认定的移动侦测 | 保存当前版本和发生时的归属快照。列表和计数以本表为准。 |
| `tb_event_signal` | 一份已采纳的独立通知 | 长期留去重凭据及结果，按配置清理通知明细。 |

> 同一来源可以有多条历史事件，最多一条 ACTIVE。先建来源，再建事件，最后建通知。不从告警表回填，不做历史表迁移。

### 前置平台依赖（不在本三表 DDL 范围内）

本契约的三份 DDL 仅覆盖事件域存储对象。现网 Voglander 尚未提供以下四项前置平台基础设施，实施事件域之前必须另立契约或明确单站最小落地方案；未就绪前须按第 02 节保持失败关闭（如 `REGISTRATION_IDENTITY_UNAVAILABLE`）：

| 前置依赖 | 现网现状 | 实施前需另行冻结的内容 |
| --- | --- | --- |
| 换代型设备/通道登记身份 | `tb_device` / `tb_device_channel` 无 `site_id`、`registration_id`、`channel_registration_id`；`OnvifDeviceManager.save` 修改 endpoint/node 时沿用原 UUID | 站点身份来源、换代触发条件（同号换设备/换端点/换凭据/换通道）、只读 `resolveEventSource` 契约与表/迁移设计 |
| 设备冻结时区 | `tb_device` 与 `tb_onvif_device` 无时区列 | 无偏移设备时间转换所需的设备级时区存储与默认值（未配置时按本契约置空 `occurred_at`） |
| 设备/通道与历史登记资源授权 | 现网 RBAC 仅支持菜单/角色功能权限（`Device:Device:Query`），无设备/通道粒度及历史登记 ACL | 资源 ACL 数据模型与历史登记权限回读接口（E13“部分通道权限”与 E27 历史权限隔离的前置条件） |
| 系统级 ONVIF 订阅租约与 `subscriptionEpoch` | 现网 `OnvifEventService` 仅为单节点操作员内存会话，无跨节点持久租约 | 跨节点订阅租约表、单来源单租约选主、`subscriptionEpoch` 递增与 `currentSubscription` 契约 |

### 三份完整 DDL

下表链接到本文末尾的完整脚本。每份脚本用于在隔离空库中一次建表，按目标方言选一份，遇同名对象应停止。现有平台库的初始化和升级遵循 [DB-01](../../../development/data-rules.md#db-01-初始化升级与数据保留)，不直接执行这些脚本。

| 目标 | 脚本 | 约定 |
| --- | --- | --- |
| SQLite 3.49 | [`sqlite.sql`](sqlite.sql) 和 [附录](#sqlite) | STRICT 表。脚本顶部 `PRAGMA foreign_keys = ON;` 仅供独立空库 CLI 执行；Spring/JDBC（如 `SqliteSchemaInitializer`）在事务内执行该 PRAGMA 无效，必须在连接层事务外开启并回读确认值为 1。 |
| MySQL 8.4 | [`mysql.sql`](mysql.sql) 和 [附录](#mysql) | InnoDB、严格模式、utf8mb4_0900_bin。保持外键与检查约束生效。 |
| PostgreSQL 17 | [`postgresql.sql`](postgresql.sql) 和 [附录](#postgresql) | UTF-8、文本列使用 C 排序规则。使用存储生成列。 |

三个脚本的当前摘要也保存在 [`SHA256SUMS`](SHA256SUMS)。摘要文件只列 SQL 输入，不包含自身摘要。

三个独立 SQL 文件和本文附录必须保持逐字节一致。实现仓库需要将同一文件复制到受支持的迁移资源目录，并在迁移清单中记录来源 SHA-256。空库脚本只负责创建事件域对象，不能直接对已有生产库执行，也不能替代正式迁移。正式迁移必须另有版本号、回滚策略和历史数据处理说明。

### 字段字典读法

`S(n)` 为 1 至 n 个字符，`Text` 为 1 至 16,384 个字符。拒绝空串、纯空白标识、NUL 和溢出，禁止截断。长文本在 MySQL 用 MEDIUMTEXT，另两库用 TEXT。`I64` 为有符号 64 位整数，`Bit` 用整数 0 或 1。SQLite 分别用 TEXT 和 INTEGER 配合长度与值域检查。

`ID` 为平台生成的 32 个小写十六进制字符组成的 UUID 字符串，去掉连字符。`Hash` 为 SHA-256 摘要的小写十六进制表示，共 64 个字符。`T` 为 30 字符的 UTC 存储时刻，精度和编码见第 14 节。仅内部生成的 channel_ref 允许空串。字段类型后标 `?` 表示可空，标“生成”表示数据库计算、应用只读。除表中注明的默认值外，必填项由写入方提供。ID、Hash、NUL、日历、时区和纳秒精度由应用写入门禁负责，DDL 长度检查不能替代这些校验。

## 10　来源身份与状态字段

**tb_event_source_state · 22 列**　身份与去重策略部分在创建后固定。设备或通道被重新分配时必须区分登记身份。临时离线、续租、节点切换和不同操作员的订阅都沿用已核实的同一来源。

| 字段 | 类型 | 含义与写入规则 |
| --- | --- | --- |
| `source_id` | ID | 主键。重连和清理通知明细都不得重新分配。 |
| `site_id` | S(128) | 服务端确认的站点。节点 ID 不代替站点。 |
| `protocol` · `event_type` | S(8) · S(32) | GB28181 或 ONVIF。类型默认且限定为 motion.detected。 |
| `device_id` · `channel_id` | S(64) · S(64)? | 平台设备和通道编码。已确认设备级来源才允许通道为空。 |
| `channel_ref` | S(64) 生成 | 复合外键专用。通道为空时生成空串，真实编码禁止为空串。该内部值不对外。 |
| `registration_id` | S(128) | 稳定的设备登记身份，创建后不可修改。设备编号被复用时必须换新，不能使用会话 ID。 |
| `channel_registration_id` | S(128)? | 通道登记身份，与 channel_id 同有同无，创建后不可修改。 |
| `source_fingerprint` | Hash | 站点内唯一的来源摘要，详见第 14 节。 |
| `source_identity` | Text | 用于核验摘要的白名单规范化来源信息，不含凭据。 |
| `dedup_strategy` | S(12) | 创建时固定且全生命周期不可修改。国标限定为 `gb1` 或 `id1`，ONVIF 限定为 `id1`、`on1-seq` 或 `on1-time`。跨节点与重启据此严格门禁，禁止动态回退。 |
| `continuity` | S(8) | PULSE 为国标触发，LIVE 为 ONVIF 有基线，GAP 为观测中断待同步。 |
| `baseline_active` | Bit? | LIVE 必填。PULSE 和 GAP 必须为空。真值基线不代表已知开始。 |
| `capture_epoch` | I64 | 默认 1。每次确认新的观测中断加 1，拒绝前一代的在途写入。当前有效 `subscriptionEpoch` 由订阅登记服务映射到该代次，二者不能互相替代。 |
| `last_sequence` · `sequence_scope` | S(64)? · S(128)? | 最近有效源序号及可比范围，成对保存。 |
| `last_order_at` | T? | 最近有效输入本身的可信源时间。该次无时间就置空。 |
| `gap_reason` · `gap_at` | S(24)? · T? | 最近中断的原因和平台确认时刻，成对保存。GAP 时必填，恢复后保留。 |
| `state_version` | I64 | 默认 1。来源状态、代次或顺序有变化时按旧值条件递增。 |
| `updated_at` | T | 来源行最后一次有效写入时刻。 |

中断原因限定为 OFFLINE、DELETED、SUBSCRIPTION_LOST、OBSERVATION_GAP。国标来源无状态基线、顺序或中断字段。活动事件由第 13 节的唯一键定位，来源表无需维护反向指针。

`site_id` 的权威来源是设备登记所属站点，单站部署也必须在登记服务提供固定站点值，不能由通知报文或客户端筛选参数伪造。`registration_id`、`channel_registration_id` 与 `dedup_strategy` 创建后禁止应用层更新；端点、节点、凭据、物理设备或去重策略发生换代时必须创建新身份和新 `source_id`，仅改名不换代。旧会话携带的登记身份与当前登记不一致时拒绝写入。

## 11　业务事件字段

**tb_event · 28 列**　创建后，身份、归属、名称、发生时间和首次接收时间固定。历史登记身份（`registration_id`、`channel_registration_id`）保存在不可变的 `tb_event_source_state` 中，经 `source_id` 关联回读授权。内部顺序推进不一定引起公开变更。

| 字段 | 类型 | 含义与写入规则 |
| --- | --- | --- |
| `event_id` · `source_id` | ID · ID | 事件主键与来源引用。续接、恢复和重放均沿用原事件 ID。 |
| `site_id` · `protocol` | S(128) · S(8) | 与来源一致。协议决定可用的事件模式。 |
| `event_type` | S(32) | 默认且限定为 motion.detected。 |
| `device_id` · `channel_id` | S(64) · S(64)? | 创建时核实的归属。与来源复合外键共同校验。 |
| `channel_ref` | S(64) 生成 | 同来源表的内部通道比较规则，保证空通道也参与外键校验。 |
| `device_name` · `channel_name` | S(255)? 各一 | 名称快照。通道未知时通道名称必须为空。 |
| `source_key` · `original_type` | S(128)? · S(1024) | 公开来源键：ONVIF 写入第 14 节 `skey1` 编码的 64 位小写十六进制 SHA-256 摘要，国标固定为 `NULL`。原始类型使用第 02 节固定文本。 |
| `event_mode` · `status` | S(8) 各一 | 国标为 INSTANT / OCCURRED。ONVIF 为 DURATION，状态可为 ACTIVE、UNKNOWN 或 ENDED。 |
| `revision` | I64 | 默认 1。瞬时事件恒为 1。UNKNOWN 和 ENDED 至少为 2。 |
| `active_slot` | 整数? 生成 | ACTIVE 时为 1，其他状态为 NULL。禁止应用手填。 |
| `occurred_at` · `received_at` | T? · T | 可信发生时间与触发本次事件的首次接收时间。 |
| `updated_at` | T | 最后一次公开变更时刻，与 revision 同步刷新。 |
| `last_observed_at` · `ended_at` | T? 各一 | 瞬时均空。持续事件 `last_observed_at` 必须单调非递减；有可信恢复时间时 `ended_at = last_observed_at` 且不早于 `occurred_at` 和原 `last_observed_at`。 |
| `search_at` | T 生成 | COALESCE(occurred_at, received_at)，与状态更新无关。 |
| `description` · `source_level` | S(1024)? · S(64)? | 脱敏描述与来源级别。保留设备原意（`Sip-Proxy` 1.8.10 升级前国标 `description` 为 `NULL`）。 |
| `correlation_key` | Hash? | 同次移动的可信标识及其有效范围的摘要。用于跨中断续接。 |
| `last_sequence` · `sequence_scope` | S(64)? · S(128)? | 该事件最近一次有效变化的序号和可比范围，同有同无。 |
| `last_order_at` | T? | 与上面序号对应的可信源时间。持续事件至少有源序号或源时间之一。 |

`eventName` 由类型映射，`sourceType` 固定为 DEVICE，`timeSource` 由 occurred_at 有无派生。持续时长按第 03 节截断后毫秒差值 `endedTime - occurredTime` 计算。内部列和明细不会进入核心响应。

`device_name`、`channel_name`、`description` 和 `source_level` 是首次创建时的快照。后续通知中的变化只进入诊断，不修改历史事件，不增加 `revision`，也不发送 `event.updated`。事件的公开字段只有状态、可信时间、有效关联和版本按第 04 节变化规则更新。

## 12　通知凭据与明细字段

**tb_event_signal · 18 列**　一次采纳写入一行。前七列长期保留，第八列记录清理时间，其余十列可以一起清空。重传不追加行，不延长保留期。

| 长期字段 | 类型 | 含义与写入规则 |
| --- | --- | --- |
| `signal_id` · `source_id` | ID · ID | 通知主键与来源引用。站点、协议、设备和通道从不可变的来源身份取得。 |
| `dedup_key` | Hash | 同一来源内的一份通知凭据，清理后仍命中。 |
| `received_at` | T | 首次平台接收时刻。决定明细期限。 |
| `outcome` | S(12) | 只写最终结果，见下表。没有待处理或等待补偿状态。 |
| `event_id` · `event_revision` | ID? · I64? | 事件及该次处理时的版本。后续版本变化不反写本行。 |
| `detail_cleared_at` | T? | 首次清理成功的时刻。未清时为空。 |

| 可清理字段 | 类型 | 清理前的要求 |
| --- | --- | --- |
| `signal_type` · `active` | S(10)? · Bit? | 类型必有。TRIGGER 无布尔值，ACTIVE 为 1，INACTIVE 为 0，SNAPSHOT 必须有 0 或 1。 |
| `original_type` · `occurred_at` | S(1024)? · T? | 原始类型必有。源时间有歧义时为空。 |
| `subscription_epoch` | S(128)? | 该订阅的代次。与共享来源的采集代次分开。 |
| `source_notification_id` · `source_event_id` | S(256)? 各一 | 原始通知标识和同次移动标识，分别承担去重和关联。 |
| `source_sequence` · `sequence_scope` | S(64)? · S(128)? | 可信源序号及其作用域，成对出现。 |
| `attributes_text` | Text? | 白名单字段按第 14 节的键值对列表编码，含国标 SN、方式、类型、级别或 ONVIF 操作。禁存原报文。 |

| outcome | 事件与版本 | 允许的情形 |
| --- | --- | --- |
| CREATED | 有 ID，版本 1 | 国标独立触发或 ONVIF 明确新激活。 |
| UPDATED | 有 ID，版本至少 2 | 有效观测推进、恢复或有证据的续接。 |
| OBSERVED | 有 ID，版本保持原值 | 同源持续激活仅推进内部顺序。 |
| BASELINE | 两者均空 | `SNAPSHOT`、无可配对事件的恢复或重复 `ACTIVE=true` 基线。重复 `ACTIVE=true` 允许写 `BASELINE`，但不得创建事件、增加版本或发布 SSE。 |

## 13　主键、唯一约束与索引

**三张表分别以 source_id、event_id、signal_id 为主键。** 三种数据库均建立下列五个唯一约束及三个外键。下表用 B 表示有序列组 `(source_id, site_id, protocol, device_id, channel_ref)`。

| 约束名 | 列或引用方向 | 保证 |
| --- | --- | --- |
| `uq_es_identity` | site_id, source_fingerprint | 同站同源只建立一行。 |
| `uq_es_binding` | 来源表 B | 为事件的复合外键提供唯一目标。 |
| `uq_ev_source_event` | source_id, event_id | 为通知关联事件提供唯一目标。 |
| `uq_ev_active` | source_id, active_slot | 同源最多一个值为 1 的活动位置。其他状态可并存。 |
| `uq_sg_dedup` | source_id, dedup_key | 两列均非空。重传、并发及裁剪后重放均受约束。 |
| `fk_ev_source` | 事件 B 指向来源 B | 站点、协议、设备与通道不能错挂。 |
| `fk_sg_source` | 通知 source_id 指向来源主键 | 没有关联事件时仍须有来源。 |
| `fk_sg_event` | 通知的 source_id, event_id 指向同源事件 | 有事件 ID 时必须指向同来源的记录。 |

### 查询索引

| 索引名 | 有序列组 | 用途 |
| --- | --- | --- |
| `ix_es_asset` | site_id, registration_id, protocol, continuity | 按登记身份定位受中断影响的来源。 |
| `ix_ev_time` | site_id, search_at DESC, event_id DESC | 站点时间线。 |
| `ix_ev_device` | site_id, device_id, search_at DESC, event_id DESC | 设备时间线。 |
| `ix_ev_channel` | site_id, device_id, channel_id, search_at DESC, event_id DESC | 通道筛选及排序。 |
| `ix_ev_resume` | source_id, correlation_key, status | 定位可能续接的 UNKNOWN。 |
| `ix_sg_event` | source_id, event_id, event_revision | 追溯某事件各次处理结果。 |
| `ix_sg_retention` | detail_cleared_at, received_at, signal_id | 定位尚未清理的到期通知。 |

MySQL 额外显式建立 `ix_ev_binding`，列组为 B，供子表外键使用。三库均不做级联删除或更新。没有指向设备、通道、告警表的外键。授权依据事件经 `source_id` 关联的不可变 `tb_event_source_state.(site_id, registration_id, channel_registration_id)` 和历史资源权限，第 06 节的列表、计数、详情及事件投递共用同一范围。既有非事件主题继续沿用当前 SSE 授权边界。

## 14　身份、时间与通知去重

**来源、公开来源键、通知和同次移动分别计算。** 四个摘要用途独立。既有键的编码保持稳定，变更编码前必须证明历史凭据仍能命中。

### 统一编码

- **存储时刻**　使用 `YYYY-MM-DDTHH:mm:ss.fffffffffZ`，年份 0001–9999，固定九位小数。不足补零，保留有效纳秒。数据库只校验长度，应用必须校验日历、偏移、格式、精度、NUL、未来漂移和时区。HTTP 与 SSE 回读按第 03 节使用有符号 64 位 Unix 毫秒（`int64`），转换时向下截断纳秒并禁止把截断后的时间重新写回存储。不能无损表示或可信性不满足的源时间按不可用处理。
- **序号**　归一为无符号十进制文本，去掉多余前导零，零写作 0。按整数比较。序号作用域包含可信的计数来源与复位边界。范围不同不可直接比较。
- **摘要输入**　用 UTF-8，无字节序标记。空值编码为 N。字符串用 S 加八位大写十六进制字节数，再接原字节。列表用 L 加八位大写十六进制元素个数，再依次编码每项。布尔值先转成字符串 1 或 0。列表首项为下表标签，按给定顺序编码后做 SHA-256。摘要以小写十六进制保存。保留标识大小写，禁止用分隔符直接拼接。
- **摘要计算**　`source_fingerprint`、`source_key`（ONVIF）、`dedup_key` 和 `correlation_key` 都等于对应规范化字节序列的 SHA-256。输入不附加换行、空格、JSON 标记或平台时间。摘要前先完成所有字段门禁，字段不完整时不计算备用摘要，也不写入通知表。
- **可信时间**　设备时间必须在平台接收时刻前后 24 小时以内，超出范围只保留 `receivedTime` 并记录 `UNTRUSTED_DEVICE_TIME`。无偏移时间只使用登记时冻结的设备时区，登记没有时区时保留空值。闰秒、非法日历、回拨（早于事件 `occurred_at` 或既有 `last_observed_at`）和无法唯一转换的时间均按不可用处理。可靠序号仍可推进状态，但不会填充不可用的起止时间。
- **诊断属性**　`attributes_text` 使用 `attr1` 标签和第 14 节的 `S`、`L` 编码。元素为 `[name,value]` 二元组，先对值做固定白名单校验，再按 name、value 的 UTF-8 字节升序排列，保留重复项。空值使用 N，禁止嵌套结构、原始 XML、凭据和 URL userinfo。编码结果不得超过 16,384 个字符，超限拒收。该字段只用于脱敏诊断，不参与 `dedup_key`、`source_key` 或来源指纹。

| 键与标签 | 有序输入，标签在首位 |
| --- | --- |
| 来源 `src1` | 站点、规范协议、登记 ID、设备 ID、通道登记 ID、通道 ID、事件类型、规范主题 URI、本地路径、稳定 Source 列表、稳定 Key 列表、属性名。国标主题为 Notify.Alarm，后两列表为空列表，属性名为空值。编码文本存入 `source_identity`，摘要写入 `source_fingerprint`。动态 Zone 和算法结果不进入该键。 |
| 公开来源键 `skey1` | 仅 ONVIF 使用：规范协议（`ONVIF`）、规范主题 URI、本地路径、稳定 Source 列表、稳定 Key 列表、属性名。摘要以 64 位小写十六进制写入 `tb_event.source_key` 并透出到 HTTP `sourceKey`；国标不计算 `skey1`，`source_key` 固定为 `NULL`。 |
| 通知 `id1` | 已验证的源通知 ID 作用域、稳定源通知 ID。仅当来源的 `dedup_strategy = 'id1'` 时使用。 |
| 国标 `gb1` | 报文设备编码、规范 SN、方式 `5`、嵌套类型 `2`、规范可信 `AlarmTime`。仅当来源的 `dedup_strategy = 'gb1'` 时使用；缺任一字段（含 `AlarmTime` 缺失或不可信）即拒收，不做备用降级。 |
| ONVIF 序号 `on1-seq` | 属性操作、规范布尔值、序号作用域、规范源序号。仅当来源的 `dedup_strategy = 'on1-seq'` 时使用；缺可靠序号或作用域时整条拒收，不得回退到 `on1-time`。 |
| ONVIF 时间 `on1-time` | 属性操作、规范布尔值、规范可信源时间。仅当来源的 `dedup_strategy = 'on1-time'` 时使用；缺可信源时间时整条拒收，不得回退到 `on1-seq`。 |
| 同次移动 `move1` | 可信同次标识的作用域、源事件 ID。只有可验证同次性时写入 `correlation_key`，永不单独用于通知去重。 |

ONVIF 主题按路径逐段用命名空间 URI 与本地名二元组编码。Source、Key 和诊断属性各自由名称与值二元组组成，按名称、值的 UTF-8 字节升序排列，保留重复项。只收已核实的身份字段。源通知 ID、同次标识的作用域由协议保证，不能用会话或平台接收时间补造。未能从 SDK 或原始 XML 无损取得 `PropertyOperation`、命名空间和重复项时，整条通知拒收。

每份通知严格按该来源在 `tb_event_source_state.dedup_strategy` 中锁定的策略（国标：`gb1` 或 `id1`；ONVIF：`id1`、`on1-seq` 或 `on1-time`）计算唯一摘要并存入 `dedup_key`，禁止在策略间动态切换或降级。重传时可能变化或缺失的字段不得作为优先依据。不同订阅必须算出同一份通知的同一个键。若证据不够、键对应的事实冲突或来源身份不符，拒绝推断并留下脱敏诊断。

同一 `dedup_key` 再次到达时，明细未清理则比较可比事实。事实冲突时保留第一次已提交结果，拒绝后续输入并记录 `DEDUP_FACT_CONFLICT`，不增加事件或版本。明细清理后 V1 只保证按 `source_id + dedup_key` 幂等，不再承诺识别清理前后的事实冲突，重放直接返回第一次结果。这样保留当前 68 列结构，同时明确清理后的语义边界。

所有被拒收、过时、无法排序、来源漂移、事实冲突和超预算输入都不写入 `tb_event_signal`，不改变来源或事件。平台写入结构化脱敏日志和指标，至少包含以下字段。

| 字段 | 约束 |
| --- | --- |
| `diagnosticCode` | 取 `LOSSLESS_INPUT_UNAVAILABLE`、`UNKNOWN_NAMESPACE`、`UNKNOWN_TOPIC`、`INVALID_PROPERTY_OPERATION`、`INVALID_BOOLEAN`、`MULTI_VALUE_PROPERTY`、`OVERSIZE`、`REGISTRATION_IDENTITY_UNAVAILABLE`、`STALE_SUBSCRIPTION`、`SOURCE_DRIFT`、`UNTRUSTED_DEVICE_TIME`、`UNORDERED_INPUT`、`DEDUP_FACT_CONFLICT`、`MULTIPLE_ACTIVE` 或 `UNMATCHED_RECOVERY`。 |
| `siteIdDigest`、`registrationIdDigest` | 对已核实身份做 SHA-256。身份缺失时为 `null`，不能记录原值。 |
| `protocol`、`receivedTime` | 协议使用 `GB28181` 或 `ONVIF`，接收时间使用 Unix 毫秒。 |
| `dedupKey`、`sourceSequence`、`sequenceScope` | 只有通过相应输入门禁的值才记录。未通过门禁时为 `null`。 |
| `reason` | 固定白名单短文本，长度不超过 256 个 Unicode 字符。 |

日志不得包含凭据、原始 XML、完整地址、URL userinfo、原始报文、设备密码或未脱敏的登记身份。上游重试仍按相同键进入正常流程，诊断本身不参与去重和状态排序。

## 15　写入事务与断线续接

**每份通知一次本地事务。** 国标沿用同设备分片顺序。事件 Manager 通过 Repository 在同一数据源完成写入。数据库约束负责行与引用的合法性，业务层负责认证、归一化、前后状态及实际版本校验。控制输入 `Deleted`、订阅失效和确认观测缺口不写 `tb_event_signal`，按 `source_id + capture_epoch + gap_reason` 条件更新来源并释放活动位置，重复控制输入返回已提交状态。

| 顺序 | 写入与冲突处理 |
| --- | --- |
| 1　校验来源 | 检查站点、设备和通道登记、来源身份、订阅有效性及采集代次。先排除失效输入。对登记换代采用同事务锁定或条件验证，避免检查后归属改变。 |
| 2　判断重传 | 读取来源并逐字核对规范身份与不可变的 `dedup_strategy`。按既定策略计算 `dedup_key`（缺字段直接拒收），按 `source_id` 和 `dedup_key` 查已提交结果。命中直接返回，不写状态、不填回已清明细。首次来源竞争失败时回滚重读。 |
| 3　判断先后 | 先按 `correlation_key` 查找是否命中同源 `UNKNOWN` 事件 A。若命中且与当前活动槽 B 不同，则以 **A 自身保存的 `(last_sequence, sequence_scope, last_order_at)`** 配合跨中断复位安全序号判序（不被 B 的来源水位阻断）；否则按 `tb_event_source_state` 的最后有效输入判序（优先同范围可靠序号，否则双方可信时间）。无法确认顺序、已过时或等时反向且无可靠序号时不消费。快照按第 04 节同步。 |
| 4　更新来源 | 首次插入完整基线与不可变 `dedup_strategy`，已有来源按 `state_version`、`capture_epoch` 和原连续性条件写入。当本通知仅结束历史 `UNKNOWN` 事件 A 且同源存在另一活动事件 B 时，**保持 `baseline_active = 1` 不变且不回退来源顺序水位**（仍校验来源版本并锁行）。中断也走此入口。国标不按时间淘汰独立触发。 |
| 5　写事件 | 按 `correlation_key`（优先）和 `source_id + active_slot = 1` 核查目标。A=`UNKNOWN` 且 B=`ACTIVE` 并存时：A 的 `INACTIVE` 只将 A 转 `ENDED`，A 的 `ACTIVE` 拒收并记录 `MULTIPLE_ACTIVE`。新建持续事件时检查本次输入前的基线，已为真则不新建。更新时匹配来源、事件 ID、旧状态及 revision，检查影响行数。仅内部顺序推进时不改公开版本与更新时间。 |
| 6　写通知 | 确认国标仅用 TRIGGER，ONVIF 仅用快照或变化。核对操作、处理结果与实际版本，最后插入完整通知行。禁止先插缺失结果的占位行。目标去重键冲突时整笔回滚，并在新事务回读已提交结果。活动唯一冲突、条件写零行须回滚重判。其他错误不得当作重传。 |
| 7　提交与提醒 | 事务提交后按实际公开变化通知一次。实现使用 `afterCommit` 或等价提交后钩子。回滚不发布。事件与告警各自提交、各自重试，不重跑已成功分支。推送失败依靠列表及详情恢复。 |

### 先后判断与中断

序号 10 有时间，11 无时间，下一条恢复只有时间。仅比 10 晚无法证明比 11 晚。最后有效输入的顺序字段必须整体替换，不能借用上一次非空时间。若可靠序号可证明恢复但设备时间发生回拨（早于事件 `occurred_at` 或早于既有 `last_observed_at`），舍弃不可信时间，保持既有 `last_observed_at` 不倒退，允许转 `ENDED` 且 `ended_at` 为空。

确认缺口时，核对旧代次和顺序，来源进入 GAP，采集代次加 1，清空基线，保留断前顺序。中断作为独立控制输入处理，不伪造通知。原活动记录转 UNKNOWN，释放活动位置。重连先同步基线，不能覆盖旧事件的断前证据。续接须有唯一匹配的同次摘要和跨中断可靠顺序，不能抢占其他活动事件。单个订阅结束或迟到的离线消息不得中断新的观测。

并发规则固定为先锁来源行，再锁目标事件行，最后依赖唯一键插入通知凭据。PostgreSQL 和 MySQL 使用行锁与条件更新，SQLite 使用 `BEGIN IMMEDIATE`。唯一键冲突、死锁和 SQLite `BUSY` 只重试当前事务，最多 3 次并使用指数退避，超过上限返回可重试失败。冲突回读必须在新事务中完成，不能把任何冲突当作重传成功。事务完成前不得发布 SSE，条件更新影响行数为零时回滚并重新读取当前版本。

## 16　明细保留与恢复边界

**已确认的保留策略**　去重凭据、来源身份和事件快照长期保留。通知明细按配置裁剪。V1 不建立接收表、补偿队列或推送回执表，也不承诺平台恢复提交前已经丢失的原始输入。来源和事件不可由普通清理任务删除，任何归档或删除必须另发迁移契约，先处理通知外键、历史授权和去重凭据。

### 明细清理配置

| 项目 | 契约 |
| --- | --- |
| 配置项 | `voglander.event.signal-detail-retention-days`，全局正整数，单位为连续 24 小时。未配置时暂停清理。非法值拒绝生效并记录配置错误，不解释为立即清空。 |
| 调度 | 默认每 15 分钟检查一次，应用启动不立即清理。可由 `voglander.event.signal-detail-retention-interval` 调整，必须为正时长。多节点 Redis 模式使用锁 `voglander:event:signal-retention`，本地模式只允许单节点执行。 |
| 批次与时限 | 默认每批 500 行，单轮最多运行 30 秒。批次大小和最大运行时只能通过配置调整，超过时限在当前批提交后停止，下一轮继续。 |
| 截止时刻 | 一轮固定读取配置与 UTC 时刻 `now`。截止点取 `now` 减去配置天数。只清理 `received_at` 严格小于截止点的记录，恰好相等的留到下一轮。 |
| 候选行 | 只选 `detail_cleared_at` 为空的行，按 `received_at`、`signal_id` 升序分批取主键。每批短事务，提交后继续。 |
| 条件写入 | 按已选主键再次检查未清理、`received_at < cutoff` 且 `now >= received_at`（防止本机或跨节点时钟回跳触发 `ck_sg_detail` 的 `detail_cleared_at >= received_at` 失败）。同一条 UPDATE 清空第 12 节全部十列明细并设置 `detail_cleared_at = now`。写入零行时回读确认已清、时钟回跳或不再符合条件。 |
| 并发与重跑 | 批次失败只回滚本批。下次重选符合条件的行。缩短周期从下一轮生效，延长周期不恢复已清内容。清理不产生事件变更或 SSE。 |

应用只开放整组清理操作，禁止逐列擦除、删除凭据行、修改首次接收时间或重建来源。长期保留来源映射、事件快照、同次关联依据及有效顺序。清空明细后文件大小未必缩小，容量规划仍要计入每一份不同通知的长期凭据和索引。

### 写入失败如何处理

| 场景 | 处理结果 |
| --- | --- |
| 事务失败，输入仍在 | 仅重试失败分支，沿用原首次接收时间和规范通知键。有效登记、代次与顺序仍须重新核对。事务重试遵循第 15 节的三次上限。 |
| 已提交但回执丢失 | 同一通知重放回读原结果。即使明细已清理也不新建事件、不回填明细、不重复提醒。 |
| 提交前宕机 | 不扫描或补造未提交输入。上游以后主动重发时按正常接入规则处理，无法恢复的接收时间不推算。平台不把进入内存队列视为已接收。 |
| 告警提交结果不明 | 事件凭据不能证明告警是否提交，不自动重投整包。原告警查询、确认、开关、级联及 alarm.new 语义保持独立。 |

## 17　三库验收与脚本核对

**验证设计**　业务验收覆盖 E01–E30。下列是存储层附加判据，须在三种方言下分别核验。文档与脚本静态核对不代表数据库执行或业务验收已通过。

| 编号 | 操作 | 可判定结果 |
| --- | --- | --- |
| D01 | 在各自空库核对对应脚本的结构 | 仅三张表，列数依次为 22、28、18（共 68 列），生成列必须计入列数。SQLite 使用 `pragma_table_xinfo`，不能只用 `pragma_table_info`。共 3 个主键、5 个唯一约束、3 个外键、12 个 CHECK 约束，生成列和索引符合第 13 节。 |
| D02 | 同一设备级来源并发首建，再尝试错站点、错协议、错去重策略或错通道关联 | 只保留一份身份。即使通道为空，错误归属或非法 `protocol + dedup_strategy` 组合均不能写入。 |
| D03 | 同源不同真值通知并发激活。再结束后重新激活 | 同时最多一条 ACTIVE。历史事件保留，新的独立激活获得新 ID。 |
| D04 | 同源同键并发提交，在通知插入前注入失败 | 失败不留事件、来源变更或通知凭据。成功重试仅产生一次有效变更。 |
| D05 | 写入只有基线的通知，另试跨来源事件引用、非法布尔值和错误版本 | 合法基线允许无事件。错误关联与非法组合拒绝，业务层核实真实版本。 |
| D06 | 同时刻多条、同毫秒不同纳秒、缺源时间、不同偏移的等价时刻、纳秒差值 | 三库归一结果相同，回退与排序按内部纳秒稳定，时间范围含起不含止。 |
| D07 | 在截止点前、等于和后各写一条。并发清理后再重跑 | 只清第一条的十列明细。设清理标记却残留明细或时钟回跳使 `detail_cleared_at < received_at` 时拒绝写入。首次接收时间、结果不变，无提醒。 |
| D08 | 裁剪后重放国标通知，重连尝试续接旧 UNKNOWN | 重放仍命中。续接必须有同次证据和可比顺序。无证据则保持未知。 |
| D09 | 未配置、非法配置、周期缩短或延长，另模拟进程中断 | 不误删、不恢复已清明细。重启不补未提交输入，已提交凭据继续有效。 |
| D10 | 以非十六进制 ID、NUL、纯空白标识、非法日历、超九位纳秒和非法序号写入 | 应用写入门禁拒绝，数据库长度通过不能代替业务拒绝。三库记录同一错误分类。 |
| D11 | 以并发首建、同键冲突、死锁和 SQLite `BUSY` 注入写入 | 按来源行、事件行、通知键的固定锁顺序执行，当前事务最多重试 3 次，冲突回读只在新事务完成。 |
| D12 | ONVIF operation 缺失、命名空间未确认、重复项超预算、凭据值和多值布尔输入 | 不建立或更新事件，不写通知明细，产生脱敏诊断和指标。 |
| D13 | 三库查询与 HTTP 回读同一事件（含跨毫秒边界纳秒起止时刻） | 数据库保存纳秒文本，HTTP 使用 `*Time` 64 位 Unix 毫秒，`durationMs` 严格等于 `endedTime - occurredTime`（缺失或不可信时为 `null`）。 |

### 方言依据

生成列采用 STORED。MySQL 的长文本按字节容量选型，外键不加级联动作。SQLite 每个写连接都必须在事务外开启外键（事务内执行 `PRAGMA foreign_keys = ON;` 会被静默忽略）。参见 [SQLite 生成列](https://www.sqlite.org/gencol.html)、[SQLite 外键](https://www.sqlite.org/foreignkeys.html)、[MySQL 生成列](https://dev.mysql.com/doc/refman/8.4/en/create-table-generated-columns.html)、[MySQL 检查约束](https://dev.mysql.com/doc/refman/8.4/en/create-table-check-constraints.html)、[MySQL 文本容量](https://dev.mysql.com/doc/refman/8.4/en/storage-requirements.html) 和 [PostgreSQL 生成列](https://www.postgresql.org/docs/17/ddl-generated-columns.html)。

## 评审记录

**本轮结论**　V1.0 业务、存储、线协议与 Apifox 定义（3 个 endpoint、状态 `developing`、17 条正式高级 Mock 及 `apifox-openapi.json` 导出）已完成审核修订并锁定。跨仓共享 `contract.json` 与 `lock.json` 安装、第 09 节四项前置平台契约、`Onvif-Proxy` 无损输入升级、E01–E30、D01–D13、MySQL/PostgreSQL 空库执行、业务接口测试、真实设备验收与生产实现均属于后续交付，不得在未执行时写成通过。

### 本轮冻结决定

1. **时间与线字段**　存储继续使用第 14 节的 UTC 定宽纳秒文本。HTTP 和 SSE 回读改用 `*Time` 64 位 Unix 毫秒（`int64`，范围 `[-62135596800000, 253402300799999]`），`durationMs` 固定按截断后的 `endedTime - occurredTime` 计算（保证 `occurredTime + durationMs == endedTime`），未知或不可信值返回 `null`。该决定遵循仓内 `MODEL-01`，避免把存储编码直接暴露给 Web 消费者。
2. **去重策略持久化与通知 ID 冲突**　`tb_event_source_state` 新增不可变列 `dedup_strategy`（国标限定 `gb1`/`id1`，ONVIF 限定 `id1`/`on1-seq`/`on1-time`），跨节点与重启均严格按既定策略计算 `dedup_key`、禁止按单包动态回退，三表结构调整为 **68 列（22 / 28 / 18）**。明细未清理时比较可比事实并拒绝冲突；明细清理后只保证 `source_id + dedup_key` 幂等，不再承诺永久识别事实冲突。
3. **重连代次**　确认缺口递增 `capture_epoch`，新订阅使用新的 `subscriptionEpoch`。第一份新代次快照只建立新基线。旧事件只有在同次标识和带复位边界的跨中断序号同时成立时才续接。
4. **A、B 事件恢复与并发基线**　恢复消息先按 `correlation_key` 定位事件，禁止仅按活动槽选择。当历史 `UNKNOWN` 事件 A 与新 `ACTIVE` 事件 B 并存时，A 的明确恢复按 A 自身保存的顺序水位核验并仅更新 A 为 `ENDED`，保持 B 仍为 `ACTIVE` 且 `baseline_active = 1` 不变、不回退来源顺序水位。无法唯一匹配时仅在无冲突活动事件下更新来源基线并记录诊断。
5. **编号复用与历史授权**　不可变的 `site_id`、`registration_id`、`channel_registration_id` 持久化在 `tb_event_source_state`，`tb_event` 经 `source_id` 关联回读历史登记身份。登记身份变化必须创建新的 `source_id`。旧会话拒写，旧事件按旧登记身份授权，新登记不继承旧历史权限。
6. **诊断与拒收**　拒收、过时、来源漂移、事实冲突、无法判序和超预算输入不写 `tb_event_signal`，使用脱敏结构化日志和指标记录。平台不承诺保存提交前已经丢失的原始通知。
7. **ONVIF 采集前置**　正式事件入口必须取得 `PropertyOperation`、命名空间、Source、Key 和重复项。现网 `0.1.2` 与上游 `0.1.4` 均未满足无损输入门禁，在新版本就绪前正式入口保持关闭并记录 `LOSSLESS_INPUT_UNAVAILABLE`，不能按短名或拉取次数猜测。
8. **HTTP 鉴权与错误映射隔离**　三个事件 HTTP 接口加入 `JwtAuthInterceptor` Bearer-only 分支，复用既有的 HTTP `401 / 401` 与 `403 / 403`；`400 / 600001`、`404 / 404`、`500 / 500` 由事件控制器自身的 `@ExceptionHandler` 独立映射（遵循 `RecordingArchiveController` 模式），不修改 `GlobalExceptionHandler` 对既有旧路由的默认行为（API-01）。
9. **SSE 范围与增量能力**　动态资源授权与 `event` 前缀拦截（返回 `403 / 403` JSON）仅适用于新增的 `event.created` 和 `event.updated`，既有 `device`、`live`、`alarm` 主题及 `/api/v1/stream/events` 未登录 `401 / 600106` 保持不变。实施时须补齐 `Cache-Control: no-store`、`X-Accel-Buffering: no`、`SseEvent.id` 以及基于 `SseSubscriptionContext.sid` 的会话撤销主动断连回收。多节点事件 SSE 要求 Redis 模式。
10. **长期保留与 `sourceKey` 规范**　来源身份、事件快照和永久去重键长期保留；ONVIF `sourceKey` 统一锁定为第 14 节 `skey1` 规范化字节序列的 64 位小写十六进制 SHA-256（国标为 `null`）。事件和来源删除、归档或跨站点清退必须另发迁移契约，先处理通知外键、历史授权和去重关系。

### 旧值、新值和影响

| 边界 | 既有规则 | V1 新规则 | 影响和适配 |
| --- | --- | --- | --- |
| 新事件 HTTP 时间 | 新 Web 时间字段使用 `*Time` 和 Unix 毫秒 | `occurredTime`、`receivedTime`、`updatedTime`、`lastObservedTime`、`endedTime` 使用 64 位 Unix 毫秒（`int64`），`durationMs = endedTime - occurredTime`，数据库内部保留纳秒文本 | 新增 VO/Assembler 转换。旧接口不变。 |
| 新事件 HTTP 认证与错误 | Bearer-only 路由由 `JwtAuthInterceptor` 返回 `401 / 401` 与 `403 / 403`；旧路由错误走 `GlobalExceptionHandler` | 三个事件 HTTP 接口加入 Bearer-only 分支并复用 `Device:Device:Query`、`401 / 401`、`403 / 403`；`400 / 600001`、`404 / 404`、`500 / 500` 由控制器 `@ExceptionHandler` 独立映射 | 不改动 `GlobalExceptionHandler` 和旧接口行为（API-01）。 |
| 新事件 SSE | 既有主题按 open-topic 投递；未登录返回 `401 / 600106`；无 `Cache-Control: no-store`、`X-Accel-Buffering: no`、`SseEvent.id` 或会话撤销断连 | 保留既有主题与 `401 / 600106`；仅事件主题增加精准订阅校验（非法 `event` 前缀返回 `403 / 403` JSON）、动态资源授权、事件帧 `id`、安全响应头与 `sid` 撤销主动关闭连接 | 需在 `SseController`、`SseEvent`、`SseSubscriptionContext` 和双总线实现增量适配，不影响既有主题。 |
| 协议标识 | `DeviceEvent` 和 GB handler 使用小写协议标识 | 事件存储和线契约使用大写 `GB28181`、`ONVIF` | 适配层归一化，旧分发器继续收到原始小写值。 |

### 跨仓交接状态

| 角色 | 当前记录 | 状态 |
| --- | --- | --- |
| Voglander | 基线 `293b530d93dfece15f9f1fad73ce35febed31f7e`（`dev`，目标 PR `#527`） | 契约输入为本文、三份独立 SQL、`apifox-openapi.json` 与 `MANIFEST.json`。前置平台契约、应用实现、独立 QA 和迁移 PR 另行提交。 |
| 平台前置依赖 | 见第 09 节四项清单 | 换代登记身份、设备时区、设备/通道与历史登记 ACL、跨节点 ONVIF 订阅租约均未在现网实现，实施前须先冻结对应契约。 |
| GB28181 提供方 | `gb28181-server` 1.8.10（通知规范引用已固定） | 适配器须校验嵌套 `Info.AlarmType` 并处理 `ServerNotifyEvent` 缺失 SIP 注册设备号（归属消歧或上游增强）；`1.8.10` 无 `AlarmDescription` 绑定前 `description` 固定为 `null`。须提交脱敏报文样例与制品 SHA。 |
| ONVIF 提供方 | 现网 `0.1.2` 与上游 `0.1.4` 均不满足无损输入门禁 | `0.1.4` 仍使用 `Map` 覆盖重复项、`Xml.elements(..., 64)` 静默截断、`topic` 丢失命名空间 URI 且无 `GetEventProperties`。须待新版本提供无损有序对与 `GetEventProperties` 后才允许启用正式采集。 |
| HTTP 消费方 | Voglander 前端与 Apifox 项目 `6629203` | Apifox 3 个 endpoint（`developing`）与 17 条正式高级 Mock 已就位；仍需双仓按 `apifox:freeze` + `shared_contract.py --install` 成对发布并合入同版 `contract.json` 与 `lock.json`。 |
| 场景与摘要 | E01–E30、D01–D13 | 场景设计已锁定，均未执行；执行结果必须在开发和独立 QA 记录中分别填写完整候选 SHA 与实跑统计。 |

### DDL 与验证证据

三份脚本包含 **68 列（22 / 28 / 18）**、3 个主键、5 个唯一约束、3 个外键、4 个生成列、12 个 CHECK 约束和 7 个通用索引，MySQL 另有 `ix_ev_binding`。独立脚本的当前 SHA-256 如下（同步记录于 [`SHA256SUMS`](SHA256SUMS) 与 [`MANIFEST.json`](MANIFEST.json)）。复制到实现仓库或生成迁移资源后必须重新计算并记录目标文件摘要。

| 文件 | SHA-256 |
| --- | --- |
| [`sqlite.sql`](sqlite.sql) | `8e225bdc2a58c8ec37cca7a03f750b968aefed1dbdbd3fdb440eac8e19ddd9db` |
| [`mysql.sql`](mysql.sql) | `6e904b4432c56f94d89639c09b142ff5edc69a6e493f7ff2e6370533d2690419` |
| [`postgresql.sql`](postgresql.sql) | `753788c4131edaa0f84ae780d2885926cd7484e5530741be97585aa0bbfe83fe` |

SQLite 空库脚本已按独立文件在隔离内存库中执行校验（三表 `pragma_table_xinfo` 列数 22/28/18、7 个索引、外键开启、`dedup_strategy` 非法组合拒写与 E26 并存场景均已核验）。MySQL 8.4 和 PostgreSQL 17 仍需在各自版本的隔离空库实跑验证。以下命令用于静态与离线门禁核对，不能代替 MySQL/PostgreSQL 实库执行：

```sh
sha256sum -c docs/contracts/device-event/v1/SHA256SUMS
python3 -B scripts/governance/gate.py docs
python3 -B scripts/backend-regression/shared_contract.py
git diff --check origin/dev
```

应用写入门禁仍必须单独验证小写十六进制、NUL、空白标识、日历、时区、纳秒精度、序号格式、ONVIF 解析预算和错误 HTTP 映射。静态 DDL 通过不代表这些业务约束已经通过。

### Apifox 定义证据

已在 Voglander 项目 `6629203` 的活动主分支 `6336767`、模块 `5669278`、目录 `102494920` 更新并回读以下 3 个 endpoint（状态均为 `developing`）及 17 条正式高级 Mock（均配置 `disableMockJs: true`、`disableTemplating: true`，通过请求头 `X-Voglander-Scenario` 精确匹配）。回读核对了方法、路径、operationId、Bearer 鉴权（无重复 `Authorization` 头参数）、严格 OpenAPI 3.0.1 schema（无 `const`、全量 `int64`/`int32` 格式、锁定错误业务码枚举）、`responseExamples` 与 17 条 Mock 配置。[`apifox-openapi.json`](apifox-openapi.json) 是当前分支的脱敏 OpenAPI 3.0.1 导出（SHA-256 `ba9eb50b5b70d2ec9230f0fa4c2992f2178534f24a894cf30ffec1b7eeaf51ed`）。前后端共享 `contract.json` 和 `lock.json` 仍需按公共流程成对生成并安装到两端，安装并合入前不能宣称跨仓一致性已通过。

| operationId | Apifox endpoint | 状态 | 回读结果 |
| --- | ---: | --- | --- |
| `device-event.v1.page` | `552102476` | `developing` | `POST /api/v1/events/page`，含 `200`/`400`/`401`/`403`/`500` schema、6 个示例与 6 条高级 Mock（`17931968`–`17931991`）。 |
| `device-event.v1.get` | `552102619` | `developing` | `GET /api/v1/events/{eventId}`，含 `200`/`400`/`401`/`403`/`404`/`500` schema、6 个示例与 6 条高级 Mock（`17931994`–`17932007`）。 |
| `device-event.v1.types` | `552102655` | `developing` | `GET /api/v1/events/types`，含 `200`/`400`/`401`/`403`/`500` schema、5 个示例与 5 条高级 Mock（`17932008`–`17932012`）。 |

## 建表脚本附录

### SQLite

```sql
-- Voglander 设备感知事件契约 V1.0  |  SQLite 3.49
-- 空库结构设计。顺序为来源、事件、通知。遇同名对象停止，不删除、替换或迁移数据。
-- 时间均为 UTC 定宽文本 YYYY-MM-DDTHH:mm:ss.fffffffffZ。生成列不由应用赋值。
-- DDL 以外的输入规范、状态迁移和明细清理规则见配套契约第 09–17 节。

-- 仅用于独立空库 CLI 执行；事务内执行 PRAGMA 无效，应用/迁移连接必须在事务外开启并回读外键开关。
PRAGMA foreign_keys = ON;

-- 1. 来源身份与最新有效顺序。无业务事件时也可存在。
CREATE TABLE tb_event_source_state (
    source_id                 TEXT NOT NULL CHECK (length(source_id) = 32),
    site_id                   TEXT NOT NULL CHECK (length(site_id) BETWEEN 1 AND 128),
    protocol                  TEXT NOT NULL CHECK (length(protocol) BETWEEN 1 AND 8),
    event_type                TEXT NOT NULL DEFAULT 'motion.detected' CHECK (length(event_type) BETWEEN 1 AND 32),
    device_id                 TEXT NOT NULL CHECK (length(device_id) BETWEEN 1 AND 64),
    channel_id                TEXT CHECK (length(channel_id) BETWEEN 1 AND 64),
    channel_ref               TEXT GENERATED ALWAYS AS (COALESCE(channel_id, '')) STORED,
    registration_id           TEXT NOT NULL CHECK (length(registration_id) BETWEEN 1 AND 128),
    channel_registration_id   TEXT CHECK (length(channel_registration_id) BETWEEN 1 AND 128),
    source_fingerprint        TEXT NOT NULL CHECK (length(source_fingerprint) = 64),
    source_identity           TEXT NOT NULL CHECK (length(source_identity) BETWEEN 1 AND 16384),
    dedup_strategy            TEXT NOT NULL CHECK (length(dedup_strategy) BETWEEN 1 AND 12),
    continuity                TEXT NOT NULL CHECK (length(continuity) BETWEEN 1 AND 8),
    baseline_active           INTEGER,
    capture_epoch             INTEGER NOT NULL DEFAULT 1,
    last_sequence             TEXT CHECK (length(last_sequence) BETWEEN 1 AND 64),
    sequence_scope            TEXT CHECK (length(sequence_scope) BETWEEN 1 AND 128),
    last_order_at             TEXT CHECK (length(last_order_at) = 30),
    gap_reason                TEXT CHECK (length(gap_reason) BETWEEN 1 AND 24),
    gap_at                    TEXT CHECK (length(gap_at) = 30),
    state_version             INTEGER NOT NULL DEFAULT 1,
    updated_at                TEXT NOT NULL CHECK (length(updated_at) = 30),
    CONSTRAINT pk_es PRIMARY KEY (source_id),
    CONSTRAINT uq_es_identity UNIQUE (site_id, source_fingerprint),
    CONSTRAINT uq_es_binding UNIQUE (source_id, site_id, protocol, device_id, channel_ref),
    CONSTRAINT ck_es_type CHECK (
        event_type = 'motion.detected' AND state_version >= 1 AND capture_epoch >= 1
    ),
    CONSTRAINT ck_es_channel CHECK (
        (channel_id IS NULL AND channel_registration_id IS NULL)
        OR (channel_id IS NOT NULL AND channel_registration_id IS NOT NULL)
    ),
    CONSTRAINT ck_es_seq CHECK (
        (last_sequence IS NULL AND sequence_scope IS NULL)
        OR (last_sequence IS NOT NULL AND sequence_scope IS NOT NULL)
    ),
    CONSTRAINT ck_es_gap CHECK (
        (gap_reason IS NULL AND gap_at IS NULL)
        OR (gap_reason IS NOT NULL AND gap_at IS NOT NULL
            AND gap_reason IN ('OFFLINE','DELETED','SUBSCRIPTION_LOST','OBSERVATION_GAP'))
    ),
    CONSTRAINT ck_es_state CHECK (
        (protocol = 'GB28181' AND dedup_strategy IN ('gb1','id1') AND continuity = 'PULSE'
            AND baseline_active IS NULL AND last_sequence IS NULL AND last_order_at IS NULL AND gap_at IS NULL)
        OR (protocol = 'ONVIF' AND dedup_strategy IN ('id1','on1-seq','on1-time') AND (
            (continuity = 'LIVE' AND baseline_active IS NOT NULL AND baseline_active IN (0,1))
            OR (continuity = 'GAP' AND baseline_active IS NULL AND gap_at IS NOT NULL)
        ))
    )
) STRICT;
CREATE INDEX ix_es_asset ON tb_event_source_state (site_id, registration_id, protocol, continuity);

-- 2. 业务事件当前版本。active_slot 只在 ACTIVE 时为 1。
CREATE TABLE tb_event (
    event_id                  TEXT NOT NULL CHECK (length(event_id) = 32),
    source_id                 TEXT NOT NULL CHECK (length(source_id) = 32),
    site_id                   TEXT NOT NULL CHECK (length(site_id) BETWEEN 1 AND 128),
    protocol                  TEXT NOT NULL CHECK (length(protocol) BETWEEN 1 AND 8),
    event_type                TEXT NOT NULL DEFAULT 'motion.detected' CHECK (length(event_type) BETWEEN 1 AND 32),
    device_id                 TEXT NOT NULL CHECK (length(device_id) BETWEEN 1 AND 64),
    channel_id                TEXT CHECK (length(channel_id) BETWEEN 1 AND 64),
    channel_ref               TEXT GENERATED ALWAYS AS (COALESCE(channel_id, '')) STORED,
    device_name               TEXT CHECK (length(device_name) BETWEEN 1 AND 255),
    channel_name              TEXT CHECK (length(channel_name) BETWEEN 1 AND 255),
    source_key                TEXT CHECK (length(source_key) BETWEEN 1 AND 128),
    original_type             TEXT NOT NULL CHECK (length(original_type) BETWEEN 1 AND 1024),
    event_mode                TEXT NOT NULL CHECK (length(event_mode) BETWEEN 1 AND 8),
    status                    TEXT NOT NULL CHECK (length(status) BETWEEN 1 AND 8),
    revision                  INTEGER NOT NULL DEFAULT 1,
    active_slot               INTEGER GENERATED ALWAYS AS (CASE WHEN status = 'ACTIVE' THEN 1 ELSE NULL END) STORED,
    occurred_at               TEXT CHECK (length(occurred_at) = 30),
    received_at               TEXT NOT NULL CHECK (length(received_at) = 30),
    updated_at                TEXT NOT NULL CHECK (length(updated_at) = 30),
    last_observed_at          TEXT CHECK (length(last_observed_at) = 30),
    ended_at                  TEXT CHECK (length(ended_at) = 30),
    search_at                 TEXT GENERATED ALWAYS AS (COALESCE(occurred_at, received_at)) STORED,
    description               TEXT CHECK (length(description) BETWEEN 1 AND 1024),
    source_level              TEXT CHECK (length(source_level) BETWEEN 1 AND 64),
    correlation_key           TEXT CHECK (length(correlation_key) = 64),
    last_sequence             TEXT CHECK (length(last_sequence) BETWEEN 1 AND 64),
    sequence_scope            TEXT CHECK (length(sequence_scope) BETWEEN 1 AND 128),
    last_order_at             TEXT CHECK (length(last_order_at) = 30),
    CONSTRAINT pk_ev PRIMARY KEY (event_id),
    CONSTRAINT uq_ev_source_event UNIQUE (source_id, event_id),
    CONSTRAINT uq_ev_active UNIQUE (source_id, active_slot),
    CONSTRAINT fk_ev_source FOREIGN KEY (source_id, site_id, protocol, device_id, channel_ref)
        REFERENCES tb_event_source_state (source_id, site_id, protocol, device_id, channel_ref),
    CONSTRAINT ck_ev_type CHECK (
        event_type = 'motion.detected' AND revision >= 1
        AND (channel_id IS NOT NULL OR channel_name IS NULL)
    ),
    CONSTRAINT ck_ev_seq CHECK (
        (last_sequence IS NULL AND sequence_scope IS NULL)
        OR (last_sequence IS NOT NULL AND sequence_scope IS NOT NULL)
    ),
    CONSTRAINT ck_ev_mode CHECK (
        (protocol = 'GB28181' AND event_mode = 'INSTANT' AND status = 'OCCURRED'
            AND revision = 1 AND ended_at IS NULL AND last_observed_at IS NULL
            AND correlation_key IS NULL AND last_sequence IS NULL AND last_order_at IS NULL)
        OR (protocol = 'ONVIF' AND event_mode = 'DURATION'
            AND status IN ('ACTIVE','UNKNOWN','ENDED')
            AND (status = 'ACTIVE' OR revision >= 2)
            AND (last_sequence IS NOT NULL OR last_order_at IS NOT NULL))
    ),
    CONSTRAINT ck_ev_end CHECK (
        ended_at IS NULL OR (status = 'ENDED'
            AND last_observed_at IS NOT NULL AND ended_at = last_observed_at
            AND (occurred_at IS NULL OR ended_at >= occurred_at))
    )
) STRICT;
CREATE INDEX ix_ev_time ON tb_event (site_id, search_at DESC, event_id DESC);
CREATE INDEX ix_ev_device ON tb_event (site_id, device_id, search_at DESC, event_id DESC);
CREATE INDEX ix_ev_channel ON tb_event (site_id, device_id, channel_id, search_at DESC, event_id DESC);
CREATE INDEX ix_ev_resume ON tb_event (source_id, correlation_key, status);

-- 3. 长期去重凭据与可裁剪明细。清理时只置空 signal_type 至 attributes_text。
CREATE TABLE tb_event_signal (
    signal_id                 TEXT NOT NULL CHECK (length(signal_id) = 32),
    source_id                 TEXT NOT NULL CHECK (length(source_id) = 32),
    dedup_key                 TEXT NOT NULL CHECK (length(dedup_key) = 64),
    received_at               TEXT NOT NULL CHECK (length(received_at) = 30),
    outcome                   TEXT NOT NULL CHECK (length(outcome) BETWEEN 1 AND 12),
    event_id                  TEXT CHECK (length(event_id) = 32),
    event_revision            INTEGER,
    detail_cleared_at         TEXT CHECK (length(detail_cleared_at) = 30),
    signal_type               TEXT CHECK (length(signal_type) BETWEEN 1 AND 10),
    active                    INTEGER,
    original_type             TEXT CHECK (length(original_type) BETWEEN 1 AND 1024),
    occurred_at               TEXT CHECK (length(occurred_at) = 30),
    subscription_epoch        TEXT CHECK (length(subscription_epoch) BETWEEN 1 AND 128),
    source_notification_id    TEXT CHECK (length(source_notification_id) BETWEEN 1 AND 256),
    source_event_id           TEXT CHECK (length(source_event_id) BETWEEN 1 AND 256),
    source_sequence           TEXT CHECK (length(source_sequence) BETWEEN 1 AND 64),
    sequence_scope            TEXT CHECK (length(sequence_scope) BETWEEN 1 AND 128),
    attributes_text           TEXT CHECK (length(attributes_text) BETWEEN 1 AND 16384),
    CONSTRAINT pk_sg PRIMARY KEY (signal_id),
    CONSTRAINT uq_sg_dedup UNIQUE (source_id, dedup_key),
    CONSTRAINT fk_sg_source FOREIGN KEY (source_id) REFERENCES tb_event_source_state (source_id),
    CONSTRAINT fk_sg_event FOREIGN KEY (source_id, event_id) REFERENCES tb_event (source_id, event_id),
    CONSTRAINT ck_sg_outcome CHECK (
        (outcome = 'BASELINE' AND event_id IS NULL AND event_revision IS NULL)
        OR (event_id IS NOT NULL AND event_revision IS NOT NULL AND (
            (outcome = 'CREATED' AND event_revision = 1)
            OR (outcome = 'UPDATED' AND event_revision >= 2)
            OR (outcome = 'OBSERVED' AND event_revision >= 1)
        ))
    ),
    CONSTRAINT ck_sg_seq CHECK (
        (source_sequence IS NULL AND sequence_scope IS NULL)
        OR (source_sequence IS NOT NULL AND sequence_scope IS NOT NULL)
    ),
    CONSTRAINT ck_sg_detail CHECK (
        (detail_cleared_at IS NULL AND signal_type IS NOT NULL AND original_type IS NOT NULL
            AND (
                (signal_type = 'TRIGGER' AND active IS NULL AND outcome = 'CREATED')
                OR (signal_type = 'ACTIVE' AND active IS NOT NULL AND active = 1)
                OR (signal_type = 'INACTIVE' AND active IS NOT NULL AND active = 0
                    AND outcome IN ('UPDATED','BASELINE'))
                OR (signal_type = 'SNAPSHOT' AND active IS NOT NULL AND active IN (0,1)
                    AND outcome = 'BASELINE')
            ))
        OR (detail_cleared_at IS NOT NULL AND detail_cleared_at >= received_at
            AND signal_type IS NULL AND active IS NULL AND original_type IS NULL AND occurred_at IS NULL
            AND subscription_epoch IS NULL AND source_notification_id IS NULL AND source_event_id IS NULL
            AND source_sequence IS NULL AND sequence_scope IS NULL AND attributes_text IS NULL)
    )
) STRICT;
CREATE INDEX ix_sg_event ON tb_event_signal (source_id, event_id, event_revision);
CREATE INDEX ix_sg_retention ON tb_event_signal (detail_cleared_at, received_at, signal_id);
```

### MySQL

```sql
-- Voglander 设备感知事件契约 V1.0  |  MySQL 8.4 / InnoDB
-- 空库结构设计。顺序为来源、事件、通知。遇同名对象停止，不删除、替换或迁移数据。
-- 时间均为 UTC 定宽文本 YYYY-MM-DDTHH:mm:ss.fffffffffZ。生成列不由应用赋值。
-- DDL 以外的输入规范、状态迁移和明细清理规则见配套契约第 09–17 节。

-- 要求严格 SQL 模式、外键与 CHECK 生效。每条 DDL 均需检查执行结果。

-- 1. 来源身份与最新有效顺序。无业务事件时也可存在。
CREATE TABLE tb_event_source_state (
    source_id                 VARCHAR(32) NOT NULL CHECK (CHAR_LENGTH(source_id) = 32),
    site_id                   VARCHAR(128) NOT NULL CHECK (CHAR_LENGTH(site_id) BETWEEN 1 AND 128),
    protocol                  VARCHAR(8) NOT NULL CHECK (CHAR_LENGTH(protocol) BETWEEN 1 AND 8),
    event_type                VARCHAR(32) NOT NULL DEFAULT 'motion.detected' CHECK (CHAR_LENGTH(event_type) BETWEEN 1 AND 32),
    device_id                 VARCHAR(64) NOT NULL CHECK (CHAR_LENGTH(device_id) BETWEEN 1 AND 64),
    channel_id                VARCHAR(64) CHECK (CHAR_LENGTH(channel_id) BETWEEN 1 AND 64),
    channel_ref               VARCHAR(64) GENERATED ALWAYS AS (COALESCE(channel_id, '')) STORED,
    registration_id           VARCHAR(128) NOT NULL CHECK (CHAR_LENGTH(registration_id) BETWEEN 1 AND 128),
    channel_registration_id   VARCHAR(128) CHECK (CHAR_LENGTH(channel_registration_id) BETWEEN 1 AND 128),
    source_fingerprint        VARCHAR(64) NOT NULL CHECK (CHAR_LENGTH(source_fingerprint) = 64),
    source_identity           MEDIUMTEXT NOT NULL CHECK (CHAR_LENGTH(source_identity) BETWEEN 1 AND 16384),
    dedup_strategy            VARCHAR(12) NOT NULL CHECK (CHAR_LENGTH(dedup_strategy) BETWEEN 1 AND 12),
    continuity                VARCHAR(8) NOT NULL CHECK (CHAR_LENGTH(continuity) BETWEEN 1 AND 8),
    baseline_active           SMALLINT,
    capture_epoch             BIGINT NOT NULL DEFAULT 1,
    last_sequence             VARCHAR(64) CHECK (CHAR_LENGTH(last_sequence) BETWEEN 1 AND 64),
    sequence_scope            VARCHAR(128) CHECK (CHAR_LENGTH(sequence_scope) BETWEEN 1 AND 128),
    last_order_at             VARCHAR(30) CHECK (CHAR_LENGTH(last_order_at) = 30),
    gap_reason                VARCHAR(24) CHECK (CHAR_LENGTH(gap_reason) BETWEEN 1 AND 24),
    gap_at                    VARCHAR(30) CHECK (CHAR_LENGTH(gap_at) = 30),
    state_version             BIGINT NOT NULL DEFAULT 1,
    updated_at                VARCHAR(30) NOT NULL CHECK (CHAR_LENGTH(updated_at) = 30),
    CONSTRAINT pk_es PRIMARY KEY (source_id),
    CONSTRAINT uq_es_identity UNIQUE (site_id, source_fingerprint),
    CONSTRAINT uq_es_binding UNIQUE (source_id, site_id, protocol, device_id, channel_ref),
    INDEX ix_es_asset (site_id, registration_id, protocol, continuity),
    CONSTRAINT ck_es_type CHECK (
        event_type = 'motion.detected' AND state_version >= 1 AND capture_epoch >= 1
    ),
    CONSTRAINT ck_es_channel CHECK (
        (channel_id IS NULL AND channel_registration_id IS NULL)
        OR (channel_id IS NOT NULL AND channel_registration_id IS NOT NULL)
    ),
    CONSTRAINT ck_es_seq CHECK (
        (last_sequence IS NULL AND sequence_scope IS NULL)
        OR (last_sequence IS NOT NULL AND sequence_scope IS NOT NULL)
    ),
    CONSTRAINT ck_es_gap CHECK (
        (gap_reason IS NULL AND gap_at IS NULL)
        OR (gap_reason IS NOT NULL AND gap_at IS NOT NULL
            AND gap_reason IN ('OFFLINE','DELETED','SUBSCRIPTION_LOST','OBSERVATION_GAP'))
    ),
    CONSTRAINT ck_es_state CHECK (
        (protocol = 'GB28181' AND dedup_strategy IN ('gb1','id1') AND continuity = 'PULSE'
            AND baseline_active IS NULL AND last_sequence IS NULL AND last_order_at IS NULL AND gap_at IS NULL)
        OR (protocol = 'ONVIF' AND dedup_strategy IN ('id1','on1-seq','on1-time') AND (
            (continuity = 'LIVE' AND baseline_active IS NOT NULL AND baseline_active IN (0,1))
            OR (continuity = 'GAP' AND baseline_active IS NULL AND gap_at IS NOT NULL)
        ))
    )
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin;

-- 2. 业务事件当前版本。active_slot 只在 ACTIVE 时为 1。
CREATE TABLE tb_event (
    event_id                  VARCHAR(32) NOT NULL CHECK (CHAR_LENGTH(event_id) = 32),
    source_id                 VARCHAR(32) NOT NULL CHECK (CHAR_LENGTH(source_id) = 32),
    site_id                   VARCHAR(128) NOT NULL CHECK (CHAR_LENGTH(site_id) BETWEEN 1 AND 128),
    protocol                  VARCHAR(8) NOT NULL CHECK (CHAR_LENGTH(protocol) BETWEEN 1 AND 8),
    event_type                VARCHAR(32) NOT NULL DEFAULT 'motion.detected' CHECK (CHAR_LENGTH(event_type) BETWEEN 1 AND 32),
    device_id                 VARCHAR(64) NOT NULL CHECK (CHAR_LENGTH(device_id) BETWEEN 1 AND 64),
    channel_id                VARCHAR(64) CHECK (CHAR_LENGTH(channel_id) BETWEEN 1 AND 64),
    channel_ref               VARCHAR(64) GENERATED ALWAYS AS (COALESCE(channel_id, '')) STORED,
    device_name               VARCHAR(255) CHECK (CHAR_LENGTH(device_name) BETWEEN 1 AND 255),
    channel_name              VARCHAR(255) CHECK (CHAR_LENGTH(channel_name) BETWEEN 1 AND 255),
    source_key                VARCHAR(128) CHECK (CHAR_LENGTH(source_key) BETWEEN 1 AND 128),
    original_type             VARCHAR(1024) NOT NULL CHECK (CHAR_LENGTH(original_type) BETWEEN 1 AND 1024),
    event_mode                VARCHAR(8) NOT NULL CHECK (CHAR_LENGTH(event_mode) BETWEEN 1 AND 8),
    status                    VARCHAR(8) NOT NULL CHECK (CHAR_LENGTH(status) BETWEEN 1 AND 8),
    revision                  BIGINT NOT NULL DEFAULT 1,
    active_slot               SMALLINT GENERATED ALWAYS AS (CASE WHEN status = 'ACTIVE' THEN 1 ELSE NULL END) STORED,
    occurred_at               VARCHAR(30) CHECK (CHAR_LENGTH(occurred_at) = 30),
    received_at               VARCHAR(30) NOT NULL CHECK (CHAR_LENGTH(received_at) = 30),
    updated_at                VARCHAR(30) NOT NULL CHECK (CHAR_LENGTH(updated_at) = 30),
    last_observed_at          VARCHAR(30) CHECK (CHAR_LENGTH(last_observed_at) = 30),
    ended_at                  VARCHAR(30) CHECK (CHAR_LENGTH(ended_at) = 30),
    search_at                 VARCHAR(30) GENERATED ALWAYS AS (COALESCE(occurred_at, received_at)) STORED,
    description               VARCHAR(1024) CHECK (CHAR_LENGTH(description) BETWEEN 1 AND 1024),
    source_level              VARCHAR(64) CHECK (CHAR_LENGTH(source_level) BETWEEN 1 AND 64),
    correlation_key           VARCHAR(64) CHECK (CHAR_LENGTH(correlation_key) = 64),
    last_sequence             VARCHAR(64) CHECK (CHAR_LENGTH(last_sequence) BETWEEN 1 AND 64),
    sequence_scope            VARCHAR(128) CHECK (CHAR_LENGTH(sequence_scope) BETWEEN 1 AND 128),
    last_order_at             VARCHAR(30) CHECK (CHAR_LENGTH(last_order_at) = 30),
    CONSTRAINT pk_ev PRIMARY KEY (event_id),
    CONSTRAINT uq_ev_source_event UNIQUE (source_id, event_id),
    CONSTRAINT uq_ev_active UNIQUE (source_id, active_slot),
    INDEX ix_ev_binding (source_id, site_id, protocol, device_id, channel_ref),
    INDEX ix_ev_time (site_id, search_at DESC, event_id DESC),
    INDEX ix_ev_device (site_id, device_id, search_at DESC, event_id DESC),
    INDEX ix_ev_channel (site_id, device_id, channel_id, search_at DESC, event_id DESC),
    INDEX ix_ev_resume (source_id, correlation_key, status),
    CONSTRAINT fk_ev_source FOREIGN KEY (source_id, site_id, protocol, device_id, channel_ref)
        REFERENCES tb_event_source_state (source_id, site_id, protocol, device_id, channel_ref),
    CONSTRAINT ck_ev_type CHECK (
        event_type = 'motion.detected' AND revision >= 1
        AND (channel_id IS NOT NULL OR channel_name IS NULL)
    ),
    CONSTRAINT ck_ev_seq CHECK (
        (last_sequence IS NULL AND sequence_scope IS NULL)
        OR (last_sequence IS NOT NULL AND sequence_scope IS NOT NULL)
    ),
    CONSTRAINT ck_ev_mode CHECK (
        (protocol = 'GB28181' AND event_mode = 'INSTANT' AND status = 'OCCURRED'
            AND revision = 1 AND ended_at IS NULL AND last_observed_at IS NULL
            AND correlation_key IS NULL AND last_sequence IS NULL AND last_order_at IS NULL)
        OR (protocol = 'ONVIF' AND event_mode = 'DURATION'
            AND status IN ('ACTIVE','UNKNOWN','ENDED')
            AND (status = 'ACTIVE' OR revision >= 2)
            AND (last_sequence IS NOT NULL OR last_order_at IS NOT NULL))
    ),
    CONSTRAINT ck_ev_end CHECK (
        ended_at IS NULL OR (status = 'ENDED'
            AND last_observed_at IS NOT NULL AND ended_at = last_observed_at
            AND (occurred_at IS NULL OR ended_at >= occurred_at))
    )
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin;

-- 3. 长期去重凭据与可裁剪明细。清理时只置空 signal_type 至 attributes_text。
CREATE TABLE tb_event_signal (
    signal_id                 VARCHAR(32) NOT NULL CHECK (CHAR_LENGTH(signal_id) = 32),
    source_id                 VARCHAR(32) NOT NULL CHECK (CHAR_LENGTH(source_id) = 32),
    dedup_key                 VARCHAR(64) NOT NULL CHECK (CHAR_LENGTH(dedup_key) = 64),
    received_at               VARCHAR(30) NOT NULL CHECK (CHAR_LENGTH(received_at) = 30),
    outcome                   VARCHAR(12) NOT NULL CHECK (CHAR_LENGTH(outcome) BETWEEN 1 AND 12),
    event_id                  VARCHAR(32) CHECK (CHAR_LENGTH(event_id) = 32),
    event_revision            BIGINT,
    detail_cleared_at         VARCHAR(30) CHECK (CHAR_LENGTH(detail_cleared_at) = 30),
    signal_type               VARCHAR(10) CHECK (CHAR_LENGTH(signal_type) BETWEEN 1 AND 10),
    active                    SMALLINT,
    original_type             VARCHAR(1024) CHECK (CHAR_LENGTH(original_type) BETWEEN 1 AND 1024),
    occurred_at               VARCHAR(30) CHECK (CHAR_LENGTH(occurred_at) = 30),
    subscription_epoch        VARCHAR(128) CHECK (CHAR_LENGTH(subscription_epoch) BETWEEN 1 AND 128),
    source_notification_id    VARCHAR(256) CHECK (CHAR_LENGTH(source_notification_id) BETWEEN 1 AND 256),
    source_event_id           VARCHAR(256) CHECK (CHAR_LENGTH(source_event_id) BETWEEN 1 AND 256),
    source_sequence           VARCHAR(64) CHECK (CHAR_LENGTH(source_sequence) BETWEEN 1 AND 64),
    sequence_scope            VARCHAR(128) CHECK (CHAR_LENGTH(sequence_scope) BETWEEN 1 AND 128),
    attributes_text           MEDIUMTEXT CHECK (CHAR_LENGTH(attributes_text) BETWEEN 1 AND 16384),
    CONSTRAINT pk_sg PRIMARY KEY (signal_id),
    CONSTRAINT uq_sg_dedup UNIQUE (source_id, dedup_key),
    INDEX ix_sg_event (source_id, event_id, event_revision),
    INDEX ix_sg_retention (detail_cleared_at, received_at, signal_id),
    CONSTRAINT fk_sg_source FOREIGN KEY (source_id) REFERENCES tb_event_source_state (source_id),
    CONSTRAINT fk_sg_event FOREIGN KEY (source_id, event_id) REFERENCES tb_event (source_id, event_id),
    CONSTRAINT ck_sg_outcome CHECK (
        (outcome = 'BASELINE' AND event_id IS NULL AND event_revision IS NULL)
        OR (event_id IS NOT NULL AND event_revision IS NOT NULL AND (
            (outcome = 'CREATED' AND event_revision = 1)
            OR (outcome = 'UPDATED' AND event_revision >= 2)
            OR (outcome = 'OBSERVED' AND event_revision >= 1)
        ))
    ),
    CONSTRAINT ck_sg_seq CHECK (
        (source_sequence IS NULL AND sequence_scope IS NULL)
        OR (source_sequence IS NOT NULL AND sequence_scope IS NOT NULL)
    ),
    CONSTRAINT ck_sg_detail CHECK (
        (detail_cleared_at IS NULL AND signal_type IS NOT NULL AND original_type IS NOT NULL
            AND (
                (signal_type = 'TRIGGER' AND active IS NULL AND outcome = 'CREATED')
                OR (signal_type = 'ACTIVE' AND active IS NOT NULL AND active = 1)
                OR (signal_type = 'INACTIVE' AND active IS NOT NULL AND active = 0
                    AND outcome IN ('UPDATED','BASELINE'))
                OR (signal_type = 'SNAPSHOT' AND active IS NOT NULL AND active IN (0,1)
                    AND outcome = 'BASELINE')
            ))
        OR (detail_cleared_at IS NOT NULL AND detail_cleared_at >= received_at
            AND signal_type IS NULL AND active IS NULL AND original_type IS NULL AND occurred_at IS NULL
            AND subscription_epoch IS NULL AND source_notification_id IS NULL AND source_event_id IS NULL
            AND source_sequence IS NULL AND sequence_scope IS NULL AND attributes_text IS NULL)
    )
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin;
```

### PostgreSQL

```sql
-- Voglander 设备感知事件契约 V1.0  |  PostgreSQL 17
-- 空库结构设计。顺序为来源、事件、通知。遇同名对象停止，不删除、替换或迁移数据。
-- 时间均为 UTC 定宽文本 YYYY-MM-DDTHH:mm:ss.fffffffffZ。生成列不由应用赋值。
-- DDL 以外的输入规范、状态迁移和明细清理规则见配套契约第 09–17 节。

-- 1. 来源身份与最新有效顺序。无业务事件时也可存在。
CREATE TABLE tb_event_source_state (
    source_id                 VARCHAR(32) COLLATE "C" NOT NULL CHECK (CHAR_LENGTH(source_id) = 32),
    site_id                   VARCHAR(128) COLLATE "C" NOT NULL CHECK (CHAR_LENGTH(site_id) BETWEEN 1 AND 128),
    protocol                  VARCHAR(8) COLLATE "C" NOT NULL CHECK (CHAR_LENGTH(protocol) BETWEEN 1 AND 8),
    event_type                VARCHAR(32) COLLATE "C" NOT NULL DEFAULT 'motion.detected' CHECK (CHAR_LENGTH(event_type) BETWEEN 1 AND 32),
    device_id                 VARCHAR(64) COLLATE "C" NOT NULL CHECK (CHAR_LENGTH(device_id) BETWEEN 1 AND 64),
    channel_id                VARCHAR(64) COLLATE "C" CHECK (CHAR_LENGTH(channel_id) BETWEEN 1 AND 64),
    channel_ref               VARCHAR(64) COLLATE "C" GENERATED ALWAYS AS (COALESCE(channel_id, '')) STORED,
    registration_id           VARCHAR(128) COLLATE "C" NOT NULL CHECK (CHAR_LENGTH(registration_id) BETWEEN 1 AND 128),
    channel_registration_id   VARCHAR(128) COLLATE "C" CHECK (CHAR_LENGTH(channel_registration_id) BETWEEN 1 AND 128),
    source_fingerprint        VARCHAR(64) COLLATE "C" NOT NULL CHECK (CHAR_LENGTH(source_fingerprint) = 64),
    source_identity           TEXT COLLATE "C" NOT NULL CHECK (CHAR_LENGTH(source_identity) BETWEEN 1 AND 16384),
    dedup_strategy            VARCHAR(12) COLLATE "C" NOT NULL CHECK (CHAR_LENGTH(dedup_strategy) BETWEEN 1 AND 12),
    continuity                VARCHAR(8) COLLATE "C" NOT NULL CHECK (CHAR_LENGTH(continuity) BETWEEN 1 AND 8),
    baseline_active           SMALLINT,
    capture_epoch             BIGINT NOT NULL DEFAULT 1,
    last_sequence             VARCHAR(64) COLLATE "C" CHECK (CHAR_LENGTH(last_sequence) BETWEEN 1 AND 64),
    sequence_scope            VARCHAR(128) COLLATE "C" CHECK (CHAR_LENGTH(sequence_scope) BETWEEN 1 AND 128),
    last_order_at             VARCHAR(30) COLLATE "C" CHECK (CHAR_LENGTH(last_order_at) = 30),
    gap_reason                VARCHAR(24) COLLATE "C" CHECK (CHAR_LENGTH(gap_reason) BETWEEN 1 AND 24),
    gap_at                    VARCHAR(30) COLLATE "C" CHECK (CHAR_LENGTH(gap_at) = 30),
    state_version             BIGINT NOT NULL DEFAULT 1,
    updated_at                VARCHAR(30) COLLATE "C" NOT NULL CHECK (CHAR_LENGTH(updated_at) = 30),
    CONSTRAINT pk_es PRIMARY KEY (source_id),
    CONSTRAINT uq_es_identity UNIQUE (site_id, source_fingerprint),
    CONSTRAINT uq_es_binding UNIQUE (source_id, site_id, protocol, device_id, channel_ref),
    CONSTRAINT ck_es_type CHECK (
        event_type = 'motion.detected' AND state_version >= 1 AND capture_epoch >= 1
    ),
    CONSTRAINT ck_es_channel CHECK (
        (channel_id IS NULL AND channel_registration_id IS NULL)
        OR (channel_id IS NOT NULL AND channel_registration_id IS NOT NULL)
    ),
    CONSTRAINT ck_es_seq CHECK (
        (last_sequence IS NULL AND sequence_scope IS NULL)
        OR (last_sequence IS NOT NULL AND sequence_scope IS NOT NULL)
    ),
    CONSTRAINT ck_es_gap CHECK (
        (gap_reason IS NULL AND gap_at IS NULL)
        OR (gap_reason IS NOT NULL AND gap_at IS NOT NULL
            AND gap_reason IN ('OFFLINE','DELETED','SUBSCRIPTION_LOST','OBSERVATION_GAP'))
    ),
    CONSTRAINT ck_es_state CHECK (
        (protocol = 'GB28181' AND dedup_strategy IN ('gb1','id1') AND continuity = 'PULSE'
            AND baseline_active IS NULL AND last_sequence IS NULL AND last_order_at IS NULL AND gap_at IS NULL)
        OR (protocol = 'ONVIF' AND dedup_strategy IN ('id1','on1-seq','on1-time') AND (
            (continuity = 'LIVE' AND baseline_active IS NOT NULL AND baseline_active IN (0,1))
            OR (continuity = 'GAP' AND baseline_active IS NULL AND gap_at IS NOT NULL)
        ))
    )
);
CREATE INDEX ix_es_asset ON tb_event_source_state (site_id, registration_id, protocol, continuity);

-- 2. 业务事件当前版本。active_slot 只在 ACTIVE 时为 1。
CREATE TABLE tb_event (
    event_id                  VARCHAR(32) COLLATE "C" NOT NULL CHECK (CHAR_LENGTH(event_id) = 32),
    source_id                 VARCHAR(32) COLLATE "C" NOT NULL CHECK (CHAR_LENGTH(source_id) = 32),
    site_id                   VARCHAR(128) COLLATE "C" NOT NULL CHECK (CHAR_LENGTH(site_id) BETWEEN 1 AND 128),
    protocol                  VARCHAR(8) COLLATE "C" NOT NULL CHECK (CHAR_LENGTH(protocol) BETWEEN 1 AND 8),
    event_type                VARCHAR(32) COLLATE "C" NOT NULL DEFAULT 'motion.detected' CHECK (CHAR_LENGTH(event_type) BETWEEN 1 AND 32),
    device_id                 VARCHAR(64) COLLATE "C" NOT NULL CHECK (CHAR_LENGTH(device_id) BETWEEN 1 AND 64),
    channel_id                VARCHAR(64) COLLATE "C" CHECK (CHAR_LENGTH(channel_id) BETWEEN 1 AND 64),
    channel_ref               VARCHAR(64) COLLATE "C" GENERATED ALWAYS AS (COALESCE(channel_id, '')) STORED,
    device_name               VARCHAR(255) COLLATE "C" CHECK (CHAR_LENGTH(device_name) BETWEEN 1 AND 255),
    channel_name              VARCHAR(255) COLLATE "C" CHECK (CHAR_LENGTH(channel_name) BETWEEN 1 AND 255),
    source_key                VARCHAR(128) COLLATE "C" CHECK (CHAR_LENGTH(source_key) BETWEEN 1 AND 128),
    original_type             VARCHAR(1024) COLLATE "C" NOT NULL CHECK (CHAR_LENGTH(original_type) BETWEEN 1 AND 1024),
    event_mode                VARCHAR(8) COLLATE "C" NOT NULL CHECK (CHAR_LENGTH(event_mode) BETWEEN 1 AND 8),
    status                    VARCHAR(8) COLLATE "C" NOT NULL CHECK (CHAR_LENGTH(status) BETWEEN 1 AND 8),
    revision                  BIGINT NOT NULL DEFAULT 1,
    active_slot               SMALLINT GENERATED ALWAYS AS (CASE WHEN status = 'ACTIVE' THEN 1 ELSE NULL END) STORED,
    occurred_at               VARCHAR(30) COLLATE "C" CHECK (CHAR_LENGTH(occurred_at) = 30),
    received_at               VARCHAR(30) COLLATE "C" NOT NULL CHECK (CHAR_LENGTH(received_at) = 30),
    updated_at                VARCHAR(30) COLLATE "C" NOT NULL CHECK (CHAR_LENGTH(updated_at) = 30),
    last_observed_at          VARCHAR(30) COLLATE "C" CHECK (CHAR_LENGTH(last_observed_at) = 30),
    ended_at                  VARCHAR(30) COLLATE "C" CHECK (CHAR_LENGTH(ended_at) = 30),
    search_at                 VARCHAR(30) COLLATE "C" GENERATED ALWAYS AS (COALESCE(occurred_at, received_at)) STORED,
    description               VARCHAR(1024) COLLATE "C" CHECK (CHAR_LENGTH(description) BETWEEN 1 AND 1024),
    source_level              VARCHAR(64) COLLATE "C" CHECK (CHAR_LENGTH(source_level) BETWEEN 1 AND 64),
    correlation_key           VARCHAR(64) COLLATE "C" CHECK (CHAR_LENGTH(correlation_key) = 64),
    last_sequence             VARCHAR(64) COLLATE "C" CHECK (CHAR_LENGTH(last_sequence) BETWEEN 1 AND 64),
    sequence_scope            VARCHAR(128) COLLATE "C" CHECK (CHAR_LENGTH(sequence_scope) BETWEEN 1 AND 128),
    last_order_at             VARCHAR(30) COLLATE "C" CHECK (CHAR_LENGTH(last_order_at) = 30),
    CONSTRAINT pk_ev PRIMARY KEY (event_id),
    CONSTRAINT uq_ev_source_event UNIQUE (source_id, event_id),
    CONSTRAINT uq_ev_active UNIQUE (source_id, active_slot),
    CONSTRAINT fk_ev_source FOREIGN KEY (source_id, site_id, protocol, device_id, channel_ref)
        REFERENCES tb_event_source_state (source_id, site_id, protocol, device_id, channel_ref),
    CONSTRAINT ck_ev_type CHECK (
        event_type = 'motion.detected' AND revision >= 1
        AND (channel_id IS NOT NULL OR channel_name IS NULL)
    ),
    CONSTRAINT ck_ev_seq CHECK (
        (last_sequence IS NULL AND sequence_scope IS NULL)
        OR (last_sequence IS NOT NULL AND sequence_scope IS NOT NULL)
    ),
    CONSTRAINT ck_ev_mode CHECK (
        (protocol = 'GB28181' AND event_mode = 'INSTANT' AND status = 'OCCURRED'
            AND revision = 1 AND ended_at IS NULL AND last_observed_at IS NULL
            AND correlation_key IS NULL AND last_sequence IS NULL AND last_order_at IS NULL)
        OR (protocol = 'ONVIF' AND event_mode = 'DURATION'
            AND status IN ('ACTIVE','UNKNOWN','ENDED')
            AND (status = 'ACTIVE' OR revision >= 2)
            AND (last_sequence IS NOT NULL OR last_order_at IS NOT NULL))
    ),
    CONSTRAINT ck_ev_end CHECK (
        ended_at IS NULL OR (status = 'ENDED'
            AND last_observed_at IS NOT NULL AND ended_at = last_observed_at
            AND (occurred_at IS NULL OR ended_at >= occurred_at))
    )
);
CREATE INDEX ix_ev_time ON tb_event (site_id, search_at DESC, event_id DESC);
CREATE INDEX ix_ev_device ON tb_event (site_id, device_id, search_at DESC, event_id DESC);
CREATE INDEX ix_ev_channel ON tb_event (site_id, device_id, channel_id, search_at DESC, event_id DESC);
CREATE INDEX ix_ev_resume ON tb_event (source_id, correlation_key, status);

-- 3. 长期去重凭据与可裁剪明细。清理时只置空 signal_type 至 attributes_text。
CREATE TABLE tb_event_signal (
    signal_id                 VARCHAR(32) COLLATE "C" NOT NULL CHECK (CHAR_LENGTH(signal_id) = 32),
    source_id                 VARCHAR(32) COLLATE "C" NOT NULL CHECK (CHAR_LENGTH(source_id) = 32),
    dedup_key                 VARCHAR(64) COLLATE "C" NOT NULL CHECK (CHAR_LENGTH(dedup_key) = 64),
    received_at               VARCHAR(30) COLLATE "C" NOT NULL CHECK (CHAR_LENGTH(received_at) = 30),
    outcome                   VARCHAR(12) COLLATE "C" NOT NULL CHECK (CHAR_LENGTH(outcome) BETWEEN 1 AND 12),
    event_id                  VARCHAR(32) COLLATE "C" CHECK (CHAR_LENGTH(event_id) = 32),
    event_revision            BIGINT,
    detail_cleared_at         VARCHAR(30) COLLATE "C" CHECK (CHAR_LENGTH(detail_cleared_at) = 30),
    signal_type               VARCHAR(10) COLLATE "C" CHECK (CHAR_LENGTH(signal_type) BETWEEN 1 AND 10),
    active                    SMALLINT,
    original_type             VARCHAR(1024) COLLATE "C" CHECK (CHAR_LENGTH(original_type) BETWEEN 1 AND 1024),
    occurred_at               VARCHAR(30) COLLATE "C" CHECK (CHAR_LENGTH(occurred_at) = 30),
    subscription_epoch        VARCHAR(128) COLLATE "C" CHECK (CHAR_LENGTH(subscription_epoch) BETWEEN 1 AND 128),
    source_notification_id    VARCHAR(256) COLLATE "C" CHECK (CHAR_LENGTH(source_notification_id) BETWEEN 1 AND 256),
    source_event_id           VARCHAR(256) COLLATE "C" CHECK (CHAR_LENGTH(source_event_id) BETWEEN 1 AND 256),
    source_sequence           VARCHAR(64) COLLATE "C" CHECK (CHAR_LENGTH(source_sequence) BETWEEN 1 AND 64),
    sequence_scope            VARCHAR(128) COLLATE "C" CHECK (CHAR_LENGTH(sequence_scope) BETWEEN 1 AND 128),
    attributes_text           TEXT COLLATE "C" CHECK (CHAR_LENGTH(attributes_text) BETWEEN 1 AND 16384),
    CONSTRAINT pk_sg PRIMARY KEY (signal_id),
    CONSTRAINT uq_sg_dedup UNIQUE (source_id, dedup_key),
    CONSTRAINT fk_sg_source FOREIGN KEY (source_id) REFERENCES tb_event_source_state (source_id),
    CONSTRAINT fk_sg_event FOREIGN KEY (source_id, event_id) REFERENCES tb_event (source_id, event_id),
    CONSTRAINT ck_sg_outcome CHECK (
        (outcome = 'BASELINE' AND event_id IS NULL AND event_revision IS NULL)
        OR (event_id IS NOT NULL AND event_revision IS NOT NULL AND (
            (outcome = 'CREATED' AND event_revision = 1)
            OR (outcome = 'UPDATED' AND event_revision >= 2)
            OR (outcome = 'OBSERVED' AND event_revision >= 1)
        ))
    ),
    CONSTRAINT ck_sg_seq CHECK (
        (source_sequence IS NULL AND sequence_scope IS NULL)
        OR (source_sequence IS NOT NULL AND sequence_scope IS NOT NULL)
    ),
    CONSTRAINT ck_sg_detail CHECK (
        (detail_cleared_at IS NULL AND signal_type IS NOT NULL AND original_type IS NOT NULL
            AND (
                (signal_type = 'TRIGGER' AND active IS NULL AND outcome = 'CREATED')
                OR (signal_type = 'ACTIVE' AND active IS NOT NULL AND active = 1)
                OR (signal_type = 'INACTIVE' AND active IS NOT NULL AND active = 0
                    AND outcome IN ('UPDATED','BASELINE'))
                OR (signal_type = 'SNAPSHOT' AND active IS NOT NULL AND active IN (0,1)
                    AND outcome = 'BASELINE')
            ))
        OR (detail_cleared_at IS NOT NULL AND detail_cleared_at >= received_at
            AND signal_type IS NULL AND active IS NULL AND original_type IS NULL AND occurred_at IS NULL
            AND subscription_epoch IS NULL AND source_notification_id IS NULL AND source_event_id IS NULL
            AND source_sequence IS NULL AND sequence_scope IS NULL AND attributes_text IS NULL)
    )
);
CREATE INDEX ix_sg_event ON tb_event_signal (source_id, event_id, event_revision);
CREATE INDEX ix_sg_retention ON tb_event_signal (detail_cleared_at, received_at, signal_id);
```
