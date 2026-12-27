# 设备感知事件 V1.0 实施方案与验收范围

2026-12-26　·　方案评审稿　·　面向产品、平台、前端、协议和测试负责人

**本期交付目标**　站点管理员能为指定用户开放事件页、为设备完成登记并授予资源权限。获授权用户从“设备管理 → 设备感知事件”进入，能查到一次合法国标移动通知产生的唯一记录。设备换代后旧消息不会记到新设备，网络恢复后列表和已打开的详情都能读到最新版本。

**整体范围**　只处理 `motion.detected`。一期完成国标瞬时事件和通用查询链路，覆盖上次核查的 ①–⑪。二期完成 ⑫⑬，增加 ONVIF 正式持续事件采集。两期分别交付和签收。只有两期及相关存储判据都满足，才能宣称完整 V1.0 已闭环。

**验收分配**　43 项中，16 项归一期，16 项归二期，11 项跨期。一期要验 27 项的本期断言。核查清单中的 13 个问题按根因编号，验收场景按规格编号，数量不作一一对应。

## 1. 范围和交付边界

| 维度 | 一期交付 | 二期新增 | 本计划不交付 |
|---|---|---|---|
| 事件来源 | 已登记 GB28181 设备、可唯一归属的 NVR 通道。仅主动 `Notify.Alarm`，同时满足 `AlarmMethod=5`、`Info.AlarmType=2` | 已登记 ONVIF 设备的两个规范移动主题，由平台持续订阅 | 历史告警转事件、描述猜测、算法或视觉插件事件、跨协议合并 |
| 事件语义 | 每次可区分触发记一条 `INSTANT / OCCURRED`，版本 1。结束时间和时长为空 | `DURATION` 的 ACTIVE、UNKNOWN、ENDED，明确恢复、断线、换代及同源并存 | 人工确认或结束事件、自动抓拍、录像截取、联动规则、处置工单 |
| 用户界面 | 现有 `DeviceEventList` 的动态菜单、筛选、分页、只读详情、连接状态、失败重试。两种模式均可展示和离线验证 | 同一页面消费正式 ONVIF 数据，补协议特有边界验证 | 新首页、独立详情路由、资源树、权限管理页、时区管理页、全站 UI 改造 |
| 管理能力 | 受控的一次性运维入口，提供登记核对、补齐、明确换代、时区冻结、资源授权和撤销。沿用角色菜单管理 | 系统订阅的启停、续租、易主与故障诊断 | 新的浏览器管理 API、通用 RBAC 重构、给所有管理员自动开通站点数据 |
| 数据与协议 | 补三种数据库的菜单初始化与增量，复用登记、ACL、事件共六表。补可信国标入站上下文、查询一致性、通知恢复 | 无损 ONVIF SDK、平台租约和订阅上下文存储，另审增量 | 修改既有三张事件表的冻结结构、补偿队列、SSE 回执表、游标分页、保证每帧送达 |
| 验收 | 双仓契约、隔离业务测试、菜单升级、设备换代、前端双视口功能回放、独立 QA | 协议替身、租约竞争、状态机、跨代回放，补齐完整 V1 证据 | 本轮不做真机联调、全站回归、压测、部署、发包或发布 |

**一期可以单独交付**。页面上能显示 ONVIF 样例，只能证明展示能力。二期正式入口在无损输入和租约验证完成前保持关闭。旧告警、原 ONVIF 临时 PullPoint、设备列表、SIP 应答、级联、`alarm.new`、播放与录像保持原有行为。

### 1.1 四项待确认的范围选择

以下是本方案的推荐取舍，尚未取得产品或运维确认。它们界定估算和验收范围，不能当作已授权的线上变更。

| 需要确定 | 本方案采用的做法 | 如果选择另一种方式 |
|---|---|---|
| 谁授予资源权限 | 站点授权管理员提出明确变更，由有本机运维权限的执行人运行一次性工具。默认无资源权限，优先按角色和登记授权，支持明确的用户例外 | 要求在管理后台自助授权时，另立授权管理需求，新增独立管理权限、接口、审计与交互，不能复用只读查询权执行写操作 |
| 时区取自哪里 | 以经确认的设备配置为准，按设备登记写入 IANA 时区。报文有明确偏移时按报文解析。未知时区保持未知 | 若统一继承站点时区或新增在线设备表单，需重新确认继承、覆盖、历史解释及换代规则 |
| 如何证明通知的原始登记 | 一期必须保留可信来源、接收时刻与登记代次。按现有制品的缺口，把最小 SIP 上下文扩展计入一期，独立交付 | 若仅允许改前后端，只能签收可证明归属的子集。无法验证的来源拒收，E27 不得整体签收 |
| 撤权后浏览器何时清空 | 服务端逐请求、逐帧复核。客户端收到会话、权限变化或拒绝后立即清空相关数据，返回页面和重连时主动回读 | 若要求后台静默撤权后所有已打开页面在指定秒数内清空，需单独约定通知机制或轮询时限和负载，当前推送协议无法承诺 |

### 1.2 交付前必须能回答的三个问题

- **能否开通**　用一个指定站点、一个设备和两个通道，管理员能在新库和已有库完成配置。仅 A 通道授权用户能看到 A，不能看到 B 或设备级事件。零授权用户不能通过菜单或手填 URL 取得数据。
- **能否信任**　同一条上报重传只记录一次。旧消息在设备或通道换代后不写入新身份。受控延迟 3 秒仍保留接收时刻。若无法证明原始归属，拒收并记录原因。
- **能否恢复**　列表读取失败后可重试订阅。打开详情断线后能读到最新数据。旧响应晚到不降版，权限失效不残留数据。故障不能反向改变旧告警流程。

### 1.3 基线与责任仓

| 仓库或输入 | 核实的基线 | 责任边界 |
|---|---|---|
| [voglander](https://github.com/lunasaw/voglander/blob/0e5577d85bf89418ec7548b9061cf9e3160aef92/docs/development/device-event-v1-backend-plan.md#L306-L314) | `origin/dev`，`0e5577d85bf89418ec7548b9061cf9e3160aef92` | 站点配置、登记、资源授权、协议到业务的适配、存储、HTTP、SSE、运维入口和迁移 |
| [vue-vben-admin](https://github.com/lunasaw/voglander-vben-frontend/blob/9a55b459fe1f067cf22e7c10c5c8c95062cdf0ba/docs/superpowers/specs/2026-12-25-device-event-v1-frontend-plan.md#L172-L189) | `github/dev`，`9a55b459fe1f067cf22e7c10c5c8c95062cdf0ba` | `apps/web-antd` 现有页面、抽屉、连接、会话和离线场景。无权自行决定资源范围 |
| [Sip-Proxy](https://github.com/lunasaw/Sip-Proxy/blob/5a9483615b7a1a8008ab39de58e1571ec9730ba7/sip-gb28181/gb28181-server/src/main/java/io/github/lunasaw/gbproxy/server/transmit/request/message/notify/AlarmNotifyMessageHandler.java#L43-L57) | 平台锁定 `1.8.10`。本地源码 `5a9483615b7a1a8008ab39de58e1571ec9730ba7` 的 POM 为 `1.8.12` | 一期仅补协议侧可验证的来源和接收上下文。保留公开旧调用，独立验证后由平台升级指定制品 |
| [Onvif-Proxy](https://github.com/lunasaw/Onvif-Proxy/blob/325f599e257ff9a187464d2297ccbacfe4ad9446/onvif-client/src/main/java/io/github/lunasaw/onvif/client/EventClient.java#L23-L28) | 平台锁定 `onvif-client 0.1.2`。核对本机 `0.1.4` 和上游源码，详细通知仍是单值 Map | 二期只交付无损客户端和能力查询。平台拥有订阅、凭据、租约及业务状态。SDK 的目标制品版本待冻结 |
| 其他仓 | 设备模拟器只作报文格式参考，ZLM 无事件写入职责 | 当前不变更模拟器、ZLM、媒体链路、天眼或视觉插件 |

前后端工作树均已从相应 `dev` 建立 `fix/device-event-v1-closure`。本稿记录设计基线。开发提交、SDK 制品、共享快照和 QA 回执在各自交付时记录实际版本。

## 2. 契约和兼容性

[事件规格](https://github.com/lunasaw/voglander/blob/0e5577d85bf89418ec7548b9061cf9e3160aef92/docs/contracts/device-event/v1/README.md#L35-L57)和[只读接口约定](https://github.com/lunasaw/voglander/blob/0e5577d85bf89418ec7548b9061cf9e3160aef92/docs/contracts/device-event/v1/README.md#L240-L288)保持有效。不得因为修复页面而改变既有线字段、枚举、空值、错误体或老客户端行为。

| 接口或行为 | 必须保留 | 本次调整 |
|---|---|---|
| `GET /system/menu/permissions`、`GET /auth/codes` | 既有登录、角色、树结构和权限码 | 授权角色的设备目录下出现唯一事件页。无权角色不出现。补父目录不授予兄弟页或操作按钮 |
| `GET /api/v1/events/types` | Bearer 和 `Device:Device:Query`。返回一个移动类型及两种模式 | 不用字典成功推断资源授权或 ONVIF 已启用 |
| `POST /api/v1/events/page` | 页码 1–100000，页长 1–100，默认 1/20。筛选含起不含止。总数仅统计有权事件 | 同一请求总数和明细用同一数据视图。无有效站点或资源范围返回 403，有权但无记录返回 200、空列表、总数 0 |
| `GET /api/v1/events/{eventId}` | 返回与列表同一字段集。无权查看该资源和不存在统一 404。缺少功能权仍为 403 | 用历史登记身份授权，删除或换代后不按当前同号设备重算 |
| `GET /api/v1/stream/events` | 精确主题 `event.created,event.updated`，保留原查询令牌和 Bearer 兼容。帧 ID 为 `<eventId>:<revision>`，数据仅三个字段 | 只在提交后通知，逐帧授权。客户端用 HTTP 回读。无服务端历史重放，不把连接成功当作可见证明 |

- **错误分支**　事件 HTTP 只接受 Bearer。400/600001、401/401、403/403、404/404、500/500 保持仅 `code`、`msg`。SSE 未登录仍为 401/600106，非法事件前缀按 403 拒绝。精确订阅缺功能或资源权时可以建连，但不能收到越权帧。旧主题保持兼容。
- **数据格式**　接口不接收客户端指定的站点、登记、租约或内部授权标识。`revision` 是十进制字符串，按整数比较。库存 UTC 九位小数，HTTP 的 `*Time` 为 Unix 毫秒。时长由服务端用截断后的起止毫秒相减，不可信即空。
- **实际兼容影响**　菜单多一个子项、无归属证明的输入拒收、扩展字段不能自行选择 `id1`、接收时间改用可信接收边界。既有用户、旧告警和 SDK 旧调用要有对照用例。影响已接入网关或旧来源的切换先确认，禁止把历史数据改写为新语义。

### 2.1 前后端共同输入

当前共享版本 `vog-shared-2cc17605c90074e8`，两仓原始文件已比对。`contract.json` 的 SHA-256 为 `e7d9a84ee2c157a005abc020bb0d1b6adaf39e576caf98a8db709fa9d73ba0d9`，`lock.json` 为 `c4ee312b9272cdf5a16357fe1357376d7e4ee7568c3c9ef46b6af884e879d4ad`。

| 输入 | 当前可复用 | 待补或重新冻结 |
|---|---|---|
| HTTP 与 SSE | 17 个 HTTP 绑定、1 个 SSE 绑定，七个页面样例中推送样例与 SSE 共用 | 先按绑定逐项对照。已有错误样例可复用，缺少页面消费映射时补绑定。现有成功页样例以 ONVIF 为主，补国标瞬时、空时间、同源多条及必要的不同版本 |
| 菜单 | 现有离线授权场景能给页面入口 | 当前成功输入为顶层单页。补“设备管理 → 设备感知事件”的实际树、无权树、缺功能码及有功能码无资源四种独立输入 |
| 传输与先后顺序 | 离线环境可复用冻结响应，控制断网、重连、重复帧与延迟 | 只改变时序、复用响应时不需要新 JSON。需要新报文、响应体、状态或绑定时在 Apifox 补齐，禁止在本地手写返回体 |
| SDK | 旧版 XML、原事件和既有回调 | 冻结脱敏原生样例、时序、调用方向、失败与释放、旧接口兼容、精确制品坐标及摘要。SDK 样例与 HTTP 快照单独管理 |

**执行顺序**　缺样例的范围先做 Apifox 评审、一次导出和脱敏，前端 `pnpm apifox:freeze` 与 `pnpm apifox:import`，后端 `shared_contract.py --install`。双方各提独立契约 PR，核对原始字节和跨仓检查，合入同版 `dev` 后再做依赖新输入的业务改动。已有输入足够的内部修复直接复用。不要改写旧冻结清单来宣称新验收通过。

## 3. 一期前置工作　让指定用户和设备可用

**完成标准**　从全新库和已有库分别开始，执行人能用可重复步骤完成“识别站点 → 核对登记 → 确认设备时区 → 授菜单 → 授资源 → 正反向回读”。任何一步失败都能知道哪些对象生效、哪些未生效。不能把写测试 SQL 当成上线后的操作方式。

### 3.1 菜单和角色　①

在 [三库种子对应位置](https://github.com/lunasaw/voglander/blob/0e5577d85bf89418ec7548b9061cf9e3160aef92/sql/voglander-sqlite.sql#L428-L444) 维护同一条二级菜单，与[前端路由](https://github.com/lunasaw/voglander-vben-frontend/blob/9a55b459fe1f067cf22e7c10c5c8c95062cdf0ba/apps/web-antd/src/router/routes/modules/device.ts#L39-L47)匹配。沿用现有角色管理，菜单权限由 `tb_role_menu` 控制。

| 字段 | 值或规则 |
|---|---|
| 父目录 | `Device`，路径 `/device`。新库种子 ID 为 500。升级按稳定菜单码和路径核实，不能假定历史库 ID 相同 |
| 子菜单 | `menu_code=DeviceEventList`、`menu_type=2`、`menu_name=deviceEvent.title`、`path=/device/events`、`component=/device-event/list` |
| 可见性 | 使用 `Device:Device:Query`、沿用设备目录顺序和现有中英文标题。新库管理员可见入口，资源 ACL 初始仍为空 |
| 既有库 | 优先复用完全匹配的菜单。为既有系统管理员按原角色规则补入口，其他角色在原管理流程中明确分配。缺父目录只补必要的目录关联，除管理员既有规则外，不自动为全部查询角色开菜单或授权资源 |

- 修改 `sql/voglander.sql`、`sql/voglander-sqlite.sql`、`sql/voglander-postgresql.sql`。在 `sql/migration/{mysql,sqlite,postgresql}/` 追加同义增量，建议取下一个可用版本，当前拟为 `1.0.50-device-event-menu`。不修改 1.0.48、1.0.49 原脚本及历史摘要。
- SQLite 在 [初始化器](https://github.com/lunasaw/voglander/blob/0e5577d85bf89418ec7548b9061cf9e3160aef92/voglander-repository/src/main/java/io/github/lunasaw/voglander/repository/config/SqliteSchemaInitializer.java#L57-L80) 的结构核验和增量完成后，通过专门的数据迁移步骤执行并登记历史。菜单属于数据变更，不伪装成新增表。首次确认菜单和授权前后差异，重复启动不恢复已被管理员撤销的关联。MySQL、PostgreSQL 按部署迁移顺序执行一次，保留等价的幂等标记和冲突处理。
- 同码异路径、同路径异组件、ID 占用、父目录不唯一时停止该变更并输出冲突，禁止覆盖定制菜单或扩授同级权限。已有自定义禁用状态需人工核实。事务提交后按原机制失效角色、菜单缓存，重新取数验证。
- 从 [MenuController#getUserPermissions](https://github.com/lunasaw/voglander/blob/0e5577d85bf89418ec7548b9061cf9e3160aef92/voglander-web/src/main/java/io/github/lunasaw/voglander/web/api/menu/MenuController.java#L98-L120) 经真实角色、菜单树与 [MenuWebAssembler](https://github.com/lunasaw/voglander/blob/0e5577d85bf89418ec7548b9061cf9e3160aef92/voglander-web/src/main/java/io/github/lunasaw/voglander/web/assembler/MenuWebAssembler.java#L43-L52) 回读。参照 [BusinessTaskMenuMigrationHttpTest](https://github.com/lunasaw/voglander/blob/0e5577d85bf89418ec7548b9061cf9e3160aef92/voglander-web/src/test/java/io/github/lunasaw/voglander/repository/config/BusinessTaskMenuMigrationHttpTest.java#L63-L112) 验证新装、升级两次、撤销后重启、仅事件页角色、无权限角色及原设备页未变。

### 3.2 一次性管理入口　②③④⑤

**拟新增一个后端本地维护命令**，仅显式调用时运行。由部署侧现有受控运维账户执行。平台授权管理员负责明确目标主体、资源和时区。读写范围限定到当前固定站点。输入文件和回执存放在受限目录，不进仓库。该入口不暴露给浏览器或普通登录用户。下列动作名是设计建议，当前还不存在。

| 动作 | 必要输入 | 结果和失败处理 |
|---|---|---|
| `inspect` | 部署配置、可选设备和通道范围 | 只读列出站点、迁移状态、当前与历史登记、时区缺失、重复归属、孤立通道、现有授权。输出受控操作标识，公开日志只记数量与脱敏原因 |
| `reconcile` | 明确的设备范围、期望站点和资产版本 | 先预览新增、复用、冲突清单。按设备分批核对父子登记，可重跑。存量只补缺失登记，不批量退役、不造事件、不自动授权 |
| `set-zone`、`rotate` | 预览所得登记 ID、期望版本、确认的时区或换代原因 | 首次冻结或明确换代。回执列出新旧身份、待重登通道、待重授权范围。时区冲突或版本变化时停下重查 |
| `grant`、`revoke` | 站点、启用的 USER/ROLE、SITE/DEVICE/CHANNEL、明确的登记及作用域、ALLOW/DENY，撤销使用准确规则 ID | 先展示变更前后的有效范围，再写入或撤销单条规则。核实站点、归属和原规则版本。相同输入重跑不增加规则，误站点、以旧代次冒充当前登记或目标不一致时拒绝 |
| `verify` | 同一批次的回执和预期范围 | 重新读取登记、时区、菜单与有效权限，列待处置项。业务可见性由授权用户和对照用户的真实查询链路验证，工具不伪造登录会话 |

**实现位置**　`voglander-web` 提供独立、非 Web 的窄启动入口，显式装配所需业务组件。禁止启动常驻 HTTP、SIP、定时任务、媒体链路或自动初始化用户。`voglander-service` 编排，`voglander-manager` 复用现有登记及 ACL 方法，必要的分批查询、条件更新和校验由 `voglander-repository` 完成。工具不执行 DDL，不绕过业务校验直接改表。

**变更集约束**　输入包含操作、预期站点、目标资源、主体、期望旧值和原因。登记用已读取的登记 ID 与 `authVersion` 校验。ACL 表无独立版本列，按规则 ID、原 effect 和 `updated_at` 在同一事务内比对，必要时扩展受条件保护的仓储方法。新规则依赖现有唯一键，遇并发插入时回读后比较，禁止后一份变更静默覆盖前一份。预览采用同一套校验但不写库。

**执行保护**　默认只预览。实际写入需指定本次变更集、目标站点和预期版本，重读校验后才执行。按设备及其通道、单条 ACL 分别划事务，部分成功按回执重跑。回执记录操作者、批次、时间、动作、变更前后值、预期版本、成功或失败原因。普通日志不记录凭据、原报文、原始授权清单和完整设备标识。撤销按本批精确差异和当前版本执行，有后续人工变更时停止，不用全量覆盖。

### 3.3 站点和资源授权　②③

1. 继续通过 [EventPlatformProperties](https://github.com/lunasaw/voglander/blob/0e5577d85bf89418ec7548b9061cf9e3160aef92/voglander-manager/src/main/java/io/github/lunasaw/voglander/manager/event/EventPlatformProperties.java#L14-L41) 读取 `voglander.site-id`。站点负责人提供稳定值，同站节点一致，工具提交时必须与部署配置相同。无值或非法值时只阻断事件登记、采集与资源访问并记录原因，旧业务继续。既有数据的站点不允许靠修改配置重新归属。
2. 菜单决定入口，功能码决定可否调用，资源授权决定能看哪些事件。依次配置，三个层次不能互相代替。通过 [EventResourceAclManager#grant/revoke](https://github.com/lunasaw/voglander/blob/0e5577d85bf89418ec7548b9061cf9e3160aef92/voglander-manager/src/main/java/io/github/lunasaw/voglander/manager/event/EventResourceAclManager.java#L69-L115) 写入 `tb_event_resource_acl`，读取沿用 `authorize`、`resolveQueryScope`，复核有效登录、启用角色、权限和历史登记。显式 DENY 优先，未命中 ALLOW 默认拒绝。
3. DEVICE 权限绑定设备登记，CHANNEL 同时绑定父、子登记。只有某通道授权时不能读设备级事件。换代不复制旧登记规则。旧登记可按明确历史身份授权或撤权。SITE 规则跨登记生效，须单独展示它对旧记录和后续登记的影响。移除 DENY 可能恢复其他规则的 ALLOW，撤销前后要核对最终有效范围。
4. 登录后按相同用户验证菜单、权限码、类型、分页总数、详情与逐帧 SSE。切换角色、停用账号、撤销通道或复用设备号后再验一次。前端区分本地缺功能码和服务端 403，后者显示“当前无法查看事件，请联系管理员核对站点和资源授权”，不向普通用户透露资源是否存在。

### 3.4 存量、增量、换代和设备时间　④⑤

| 情形 | 处理规则 | 验收结果 |
|---|---|---|
| 首次启用与旧库 | 以当前有效国标资产为准，按稳定主键分页。先父设备后通道。复用 [设备指纹](https://github.com/lunasaw/voglander/blob/0e5577d85bf89418ec7548b9061cf9e3160aef92/voglander-manager/src/main/java/io/github/lunasaw/voglander/manager/manager/DeviceManager.java#L1267-L1307) 和 [通道登记](https://github.com/lunasaw/voglander/blob/0e5577d85bf89418ec7548b9061cf9e3160aef92/voglander-manager/src/main/java/io/github/lunasaw/voglander/manager/manager/DeviceChannelManager.java#L1373-L1383)，抽取同一计算方法给实时写入与补登记使用 | 重跑不多建身份。重复、孤立、未知协议逐项报告。零历史告警回填、零业务事件、零推送 |
| 正常新建、更新、注册和目录同步 | 复用原钩子。改名、瞬时离线、同一身份重新注册不换代。站点明确启用后补之前跳过的登记 | 原 ID 和授权边界不变。失败回滚，不留下半套身份 |
| 设备或通道被替换 | 端点、身份凭据、物理实体或登记归属已变化时退役旧身份。仅通道同号原地替换时要求可信替换信号或明确的 `rotate`，不靠编号推断。仅采集进程换节点不等于设备被替换 | 旧通知拒写。父换代时旧子登记一并退役。先核对当前归属，再同步新子登记，旧目录缓存不作为唯一证据。补齐前保留拒收与待同步清单 |
| 首次录入或改变时区 | 复用 [freezeDeviceTimeZone](https://github.com/lunasaw/voglander/blob/0e5577d85bf89418ec7548b9061cf9e3160aef92/voglander-manager/src/main/java/io/github/lunasaw/voglander/manager/event/EventRegistrationIdentityManager.java#L314-L347)。空值首次冻结时保留登记，更新版本。已冻结后改区触发换代，重新核对通道及授权。实际更换设备时需重新确认设备时区 | 不重算历史事件。无偏移且未配置、夏令时缺口或重叠、非法日期、超出接收前后 24 小时均不能充当可信时间 |
| 新国标来源 | 一期新建默认锁定 `gb1`。只接受登记时已确认有可靠 ID 与作用域的 `id1` 适配能力。普通 1.8.10 输入不开放自动选择 `id1`。既有来源从持久化策略回读，首包不能自行指定或更换策略 | `gb1` 缺 SN 或可信时间拒收。仅有可靠 `id1` 的来源才可在时间不可信时采用接收时间。策略变化须走新登记，旧凭据继续有效 |

**去重策略的保存边界**　一期普通国标接入只配置 `gb1`。对已经存在的 `id1` 来源，只保留原有可信适配路径，无法提供登记依据时拒收并列入升级前核查清单。新增任意来源的 `id1` 策略编辑工具不在本期范围内。平台先用不含策略的来源身份查找已有记录，再按该来源固定策略校验必需字段。首次写入由已审核的适配能力决定，不能据报文临时扩展字段猜测。并发首建时重新核对获胜来源的策略。

**关键对照**　同一份符合国标方式和嵌套类型的合成通知，无时区且无偏移得到 0 条，明确偏移得到 1 条，已冻结正确设备时区且无偏移得到 1 条。时间等价的重发只保留原 ID 和版本。同秒内不同稳定键产生两条，不能按秒合并。普通报文临时增加两项 ID 字段不能改变已定策略。

## 4. 一期后端　让事件写对、查准、失败可见

### 4.1 优先处理旧通知错归　⑥

**复现基线**　在旧登记生成的标准信号会被拒绝，但先接收原消息、再换代并重登通道、最后才归一化，旧消息能被写入新登记。输入时刻比处理时刻早 3 秒时，原实现把处理时刻当成 `receivedTime`。前者跨越历史授权边界，应优先修复。

[协议处理器](https://github.com/lunasaw/Sip-Proxy/blob/5a9483615b7a1a8008ab39de58e1571ec9730ba7/sip-gb28181/gb28181-server/src/main/java/io/github/lunasaw/gbproxy/server/transmit/request/message/notify/AlarmNotifyMessageHandler.java#L43-L57) 能拿到会话中的用户编号，但旧通知对象只转交 XML 设备编号。[网关转发](https://github.com/lunasaw/Sip-Proxy/blob/5a9483615b7a1a8008ab39de58e1571ec9730ba7/sip-gateway/gateway-gb28181/src/main/java/io/github/lunasaw/sipgateway/gb28181/forwarder/Gb28181EventForwarder.java#L72-L86) 生成转发时间。[默认入口](https://github.com/lunasaw/voglander/blob/0e5577d85bf89418ec7548b9061cf9e3160aef92/voglander-integration/src/main/java/io/github/lunasaw/voglander/intergration/wrapper/gb28181/notifier/VoglanderBusinessNotifier.java#L39-L65) 和 [备用入口](https://github.com/lunasaw/voglander/blob/0e5577d85bf89418ec7548b9061cf9e3160aef92/voglander-integration/src/main/java/io/github/lunasaw/voglander/intergration/wrapper/gb28181/notifier/VoglanderBusinessNotifierFallback.java#L31-L51) 的 `notify` 都已标注 `@Async`。只在这两个方法体内查询当前登记仍存在时间窗口。

**目标时序**

1. **建立绑定**。登记成功并提交后，平台将已核验的接入会话或传输实例与站点、设备登记、可归属的通道登记、授权版本建立不可变关联。目录换代、注销、退役时失效旧绑定。绑定键须区分同号重用，不能只用设备号、地址、节点号或报文里的序号。首次登记未完成、绑定失效、来源冲突时只拒绝 V1 分支。
2. **最早可信接收点**。Sip-Proxy 在首个可能排队的环节前采集接收时刻、接入会话的不可复用代次、已核实的发送端身份及 XML 编号。增加兼容的带上下文回调，保留旧构造器和旧监听器。SDK 只交接协议事实及不透明绑定引用，站点、资源授权和登记判定始终归平台。新旧回调不能让同一消息进入原告警两次。
3. **入队前固定**。使用平台提供的轻量只读绑定快照或不可变代次引用，固定当时的父子登记、版本及可信时间。保留已验证的必要原始字段并防止异步期间被改写。不能把登记 ID 填入设备可控的 payload，也不能在 SIP 线程同步查库或等待跨节点 RPC。绑定不存在时异步记录拒收原因，原告警继续。节点重启后只重建已重新核验的绑定。原节点留下的过期引用不能在新节点按同名设备重新绑定。
4. **统一两条处理路径**。在 `voglander-client` 为 [DeviceEvent](https://github.com/lunasaw/voglander/blob/0e5577d85bf89418ec7548b9061cf9e3160aef92/voglander-client/src/main/java/io/github/lunasaw/voglander/client/domain/event/DeviceEvent.java#L19-L48) 补兼容的内部上下文或包装对象，旧构造方式保留。`voglander-integration` 的两个通知入口共用转换代码。保留异步、分片顺序、原协议路由。归一器按可信绑定及唯一归属解析，禁止对迟到消息按当前编号重新选设备。`receivedAt` 来自首次接收，处理时钟只用于诊断耗时和检查当前有效性。
5. **事务内再验**。沿用 [DeviceEventManager](https://github.com/lunasaw/voglander/blob/0e5577d85bf89418ec7548b9061cf9e3160aef92/voglander-manager/src/main/java/io/github/lunasaw/voglander/manager/event/DeviceEventManager.java#L441-L504) 锁定来源后的二次核验，比较站点、协议、父子登记、状态和 `authVersion`。首建没有来源行时也必须保护登记。用同一事务内有效登记行锁或等价条件写防止“校验后、提交前”换代。锁父登记再锁通道，换代流程不得反向等待事件来源。SQLite 沿用现有写事务，冲突回滚重判。无法证明身份返回 `REGISTRATION_IDENTITY_UNAVAILABLE`，与既定身份不符记 `SOURCE_DRIFT`。
6. **边界验收**。覆盖首个异步点前后、分片排队、直接分发、事务中换代、同号换通道、跨节点迟到和队列拒绝。若协议或当前会话无法证明同号旧报文的来源，明确拒收此类输入，不声称仅凭时间就能区分。旧消息不得在新身份下产生来源、事件、通知凭据和 SSE。

**首个需要验证的技术点**　[当前网关回调](https://github.com/lunasaw/Sip-Proxy/blob/5a9483615b7a1a8008ab39de58e1571ec9730ba7/sip-gateway/gateway-core/src/main/java/io/github/lunasaw/sipgateway/core/api/envelope/GatewayEvent.java#L16-L23) 只有事件类型、设备编号、关联号、时间、负载和节点。建议协议仓新增可选的带上下文回调，用默认适配保留旧调用，只走一条分发路径。平台把持有者绑定在可信会话生命周期上。先在“旧代收到 → 异步暂停 → 同号换代 → 原通知放行”和“同号新设备正常上报”两组测试中分别证明 0 条、1 条。若只能做到两组都拒收，仍未达到可用标准。

**SDK 交接条件**　先在协议仓用固定替身证明连接或会话代次来自已验证的协议上下文，尤其检查无连接传输和重新登记。若证明现有扩展点能可靠传递上述必要信息，可取消额外制品变更，但必须保留同一组测试。否则按“协议样例和兼容 API → SDK 隔离验证 → 精确制品 → 平台单独升级”交付。未经验证的同号流量不作为支持范围对外承诺。

### 4.2 写入、重试和诊断　⑦

保留 [Gb28181ProtocolHandler#handleAlarm](https://github.com/lunasaw/voglander/blob/0e5577d85bf89418ec7548b9061cf9e3160aef92/voglander-integration/src/main/java/io/github/lunasaw/voglander/intergration/wrapper/gb28181/handler/Gb28181ProtocolHandler.java#L620-L660) 的旧告警分支、异常传播和调用次数。把忽略返回值的调用改成显式处理 [DeviceSignalIngestResult](https://github.com/lunasaw/voglander/blob/0e5577d85bf89418ec7548b9061cf9e3160aef92/voglander-client/src/main/java/io/github/lunasaw/voglander/client/domain/event/DeviceSignalIngestResult.java#L11-L27)。归一失败、写入结果、提交后推送是三个独立观察点。

| 结果 | 实施要求 | 不可出现 |
|---|---|---|
| ACCEPTED | 在同一事务依次更新来源、目标事件、通知凭据。仅提交后的公开变化产生一次提醒 | 提交前推送、内部顺序变化也增加公开版本 |
| DUPLICATE | 回读已提交 ID 和版本，核对尚未裁剪的事实冲突 | 重建事件、回填清理明细、再次发布 |
| REJECTED | 保留领域诊断，适配层只统计结果。记录协议、阶段、原因分类和脱敏关联值 | 重试无效输入、改投其他登记、写完整负载 |
| RETRYABLE_FAILURE | 领域层初次尝试后最多再重试 3 次。耗尽后由适配层记录终态计数与结构化告警，允许上游后续主动重发 | 再套一层重试、宣称已成功、把整包重新交给旧告警 |
| 入队失败或未预期异常 | 核对异步执行器拒绝、停机和 [分片入队返回值](https://github.com/lunasaw/voglander/blob/0e5577d85bf89418ec7548b9061cf9e3160aef92/voglander-manager/src/main/java/io/github/lunasaw/voglander/manager/event/ShardDispatcher.java#L95-L103)。分别记提交前丢弃与提交后投递失败，保留已有 SIP 应答行为 | 无声忽略、声称内存队列持久化，或用推送失败回滚数据 |

- 保留锁顺序“来源 → 目标事件 → 通知唯一键”。只重试当前失败事务，先回滚，后在新事务中判定冲突。沿用首次接收时间、去重键、原身份，重新核验其有效性。不要把所有唯一冲突都当作成功重放。
- 业务拒绝继续使用现有诊断码。排队、重试耗尽、推送失败等使用内部阶段和结果计数，不向 HTTP 增字段。移动事件路径检查 [SipMessageTracer](https://github.com/lunasaw/voglander/blob/0e5577d85bf89418ec7548b9061cf9e3160aef92/voglander-integration/src/main/java/io/github/lunasaw/voglander/intergration/wrapper/gb28181/trace/SipMessageTracer.java#L49-L55) 的前置日志，保留追踪能力，默认只记必要元信息，过滤凭据与完整负载。其他 SIP 流程的日志改造另行评审。
- 若在提交前进程退出，未持久化的通知只依赖上游重新上报。已提交后即便 SSE 丢失，仍可从 HTTP 读出。没有新建接收表、补偿任务或永久保留原始消息的要求。

### 4.3 分页与实时投递　⑧

[原分页](https://github.com/lunasaw/voglander/blob/0e5577d85bf89418ec7548b9061cf9e3160aef92/voglander-repository/src/main/java/io/github/lunasaw/voglander/repository/event/DeviceEventStore.java#L497-L543) 的两次 SQL 在并发插入时可能返回总数 1、明细 2。方案采用**单条查询取总数和当页**，兼顾超末页仍返回总数。

1. [查询服务](https://github.com/lunasaw/voglander/blob/0e5577d85bf89418ec7548b9061cf9e3160aef92/voglander-service/src/main/java/io/github/lunasaw/voglander/service/event/DeviceEventQueryService.java#L64-L111) 先验证会话、站点、功能权及有效范围。一次构建授权和筛选谓词，不能分别拼出两种可见范围。
2. 仓储使用同一语句的公共过滤结果，先选符合条件的事件键和纳秒排序键。统计分支求总数，分页分支按 `search_at DESC, event_id DESC` 取当页键，再取明细。从必有一行的统计结果左连接分页结果，最外层显式保持相同排序。只在事件 ID 非空时映射记录。空页的统计行不生成假事件。
3. 保留所有数据权限、拒绝优先、通道范围、参数绑定和大集合分块。验证边界时刻、同毫秒不同纳秒、空列表、超末页、并发写入、原索引计划。权限发生变更时重新校验有效会话和范围，旧范围结果不得返回。V1 不承诺不同请求间的分页快照。
4. 通过 [SSE 授权器](https://github.com/lunasaw/voglander/blob/0e5577d85bf89418ec7548b9061cf9e3160aef92/voglander-service/src/main/java/io/github/lunasaw/voglander/service/sse/SseDeliveryAuthorizer.java#L114-L143) 按历史来源逐帧复核。失效会话关闭，资源撤权停止相关帧。事件投递失败不影响旧主题。多节点开启事件 SSE 时要求 `sse.type=redis` 和正确的总线实例，保留启动门禁。Redis 消息丢失靠客户端回读恢复。

### 4.4 清理与多节点条件

沿用 `voglander.event.signal-detail-retention-days`，未设暂停，非法拒绝，启动不立即执行。保留现有批次上限、时间上限和严格小于截止点的十列明细裁剪。保留事件、来源、首次接收和去重凭据，清理不产生业务帧。

| 配置 | 事件推送 | 清理执行 |
|---|---|---|
| 单节点、local | 沿用本地总线 | 配置有效时单进程执行 |
| 多节点、redis | 逐帧校验和投递 | [原分布式锁](https://github.com/lunasaw/voglander/blob/0e5577d85bf89418ec7548b9061cf9e3160aef92/voglander-service/src/main/java/io/github/lunasaw/voglander/service/event/DeviceEventSignalRetentionScheduler.java#L139-L155) 互斥并续租，失锁停止下一批 |
| 多节点、local、事件 SSE 开启 | [原启动门禁](https://github.com/lunasaw/voglander/blob/0e5577d85bf89418ec7548b9061cf9e3160aef92/voglander-service/src/main/java/io/github/lunasaw/voglander/service/sse/DeviceEventSseDeploymentGuard.java#L51-L72) 拒绝 | 不能靠关闭推送绕过清理约束 |
| 多节点、local、事件 SSE 关闭 | 不投递事件 | 补独立的清理判断。配置正天数但没有合法跨节点锁时跳过并提示原因，不允许每节点各自执行 |

## 5. 一期前端　保证页面恢复到服务端确认的版本

只改 `apps/web-antd` 的事件页、事件流、详情抽屉、对应文案与测试。共用登录会话模块只增加兼容的变化通知能力，保留其它页面的现有调用。复用 Vben 和 Ant Design Vue，保留抽屉关闭后焦点、键盘可用性、窄屏换行与中英文提示。

### 5.1 连接和重连　⑨

1. 在 [list.vue](https://github.com/lunasaw/voglander-vben-frontend/blob/9a55b459fe1f067cf22e7c10c5c8c95062cdf0ba/apps/web-antd/src/views/device-event/list.vue#L493-L539) 分离输入草稿和已提交查询。仅查询、重置、翻页更新已提交条件。手动刷新、重连和推送回读沿用已提交条件。缺功能码时不得发类型、列表、详情请求或订阅。
2. 有权限先读类型与列表。首屏列表失败可手动重试，任何一次首次成功的有效列表读取都进入同一建连函数。同会话已有连接、正在连接或等待重连时不再创建第二条流。类型请求失败可单独重试，鉴权失败优先处理。
3. [useDeviceEventStream](https://github.com/lunasaw/voglander-vben-frontend/blob/9a55b459fe1f067cf22e7c10c5c8c95062cdf0ba/apps/web-antd/src/composables/useDeviceEventStream.ts#L323-L340) 给每次成功打开的连接代次发一次就绪通知，包括首次。初次连接补读当前列表和已打开详情，重连同样处理。已有流的补读成功不再触发建连。连接建立前错过的变化通过这次回读恢复。
4. 保留 1、2、4、8、16、30 秒封顶的退避和连续失败时的 HTTP 健康检查。EventSource 错误不直接解释为 401 或设备离线。探测期间若收到鉴权失败，应取消已排重连，旧代次回调不能重开连接。
5. 页面离开、缓存停用、卸载或退出时关闭连接并释放定时器和请求。重新激活按当前会话核验后再读。仅隐藏后恢复可见时合并刷新，不把隐藏时间当作设备状态。

### 5.2 列表和详情只保留一份已确认数据　⑩⑪

[外层抽屉](https://github.com/lunasaw/voglander-vben-frontend/blob/9a55b459fe1f067cf22e7c10c5c8c95062cdf0ba/packages/@core/ui-kit/popup-ui/src/drawer/use-drawer.ts#L75-L113) 没有转发内部 `refreshIfOpen`。拟由事件页创建页面级数据协调逻辑，抽屉通过明确的参数与事件，或页面作用域的依赖注入共享已确认详情。保留 `useVbenDrawer` 控制开关，取消父页经包装组件引用调用内部方法。不修改通用 Vben 组件。

| 数据 | 唯一写入规则 | 并发保护 |
|---|---|---|
| 会话与查询 | 一份已提交条件、页码、页长和查询代次。草稿独立保存 | 响应必须与会话代次、查询代次和请求序号匹配。旧请求即使未被成功取消也不得回填 |
| 列表 | 服务端决定顺序、成员与总数。按 `eventId` 去重，同毫秒不做二次排序 | 暂存响应后检查每行已确认版本。旧版本不能覆盖新版本。列表发出后若有成员变更、移除或筛选失效，丢弃过期结果并合并一次新查询 |
| 单条事件 | 每个 ID 维护已确认版本、目标版本、在途读取和待确认状态，版本以 BigInt 比较 | 同一 ID 合并并发读，不同 ID 独立取消。行和打开的抽屉共享一次读取。收到更新的目标版本时，当前读完仍落后则补读，失败保留待确认状态，不无限循环 |
| 抽屉 | 打开时显示该 ID 的上次确认值并发起详情读取，关闭清理选择、诊断和焦点 | 只有当前 ID、当前打开代次才能更新抽屉。A 切换到 B 时 A 的回包不得写入 B。关闭不取消列表仍依赖的同 ID 请求 |

**处理规则**

- `event.created`、跳版、检测到缺口时合并刷新当页和相关已打开详情。连续 `event.updated` 命中当前行或抽屉时回读一次详情。新状态可能进入或离开筛选结果、当前页没有该行或总数受影响时再查列表，服务端决定补位和总数。超末页时按有效末页回读一次，避免循环翻页。
- 推送只记录目标版本，HTTP 才能确认版本。保留 [帧去重](https://github.com/lunasaw/voglander-vben-frontend/blob/9a55b459fe1f067cf22e7c10c5c8c95062cdf0ba/apps/web-antd/src/composables/useDeviceEventStream.ts#L251-L295)。网络失败或 500 时显示“更新待确认，可重试”，允许用户重试、后续重连及可见性恢复独立触发回读，不能依赖同一帧再次投递。
- 404 时统一提示事件不存在，清除该 ID 的行和详情，防止旧请求把它加回来，重查当前页和总数。400 显示参数错误，不自动重试。401/403 关闭连接、取消请求与重连、清空选择、列表、总数、类型及版本缓存，按现有登录或无权流程处理。
- [currentSession](https://github.com/lunasaw/voglander-vben-frontend/blob/9a55b459fe1f067cf22e7c10c5c8c95062cdf0ba/apps/web-antd/src/api/session.ts#L1-L19) 是普通计数器。保留原有 API，给 `changeSession` 增加可退订的变化通知或等效响应式信号。结合登录状态、令牌及功能码变化执行清理。即使连续两次登录令牌文本相同也不能复用旧状态。仅服务端资源撤销且没有任何新消息时，客户端要在下一次回读才能获知，不能用无帧推断撤权。

### 5.3 必须补入整页回放的操作

原有 [DeviceEventList 场景](https://github.com/lunasaw/voglander-vben-frontend/blob/9a55b459fe1f067cf22e7c10c5c8c95062cdf0ba/apps/web-antd/tests/e2e/pages/device/DeviceEventList/scenarios.json#L1-L49) 保留业务断言。因首次建连增加回读，更新各场景的合法请求顺序和消费次数。原有七场景、双视口 14 次是旧基线，新增后按登记结果重新计数。

| 可复现输入 | 修复后必须看到 |
|---|---|
| 首屏分页失败，手动刷新成功，再刷新两次 | 恢复一条有效订阅。首次 open 补读，后续刷新不重复建连 |
| 首次列表返回后、连接建立前服务器产生新事件 | 建连后不用等待下一帧即可在当前有效筛选下看到最新结果 |
| 打开真实抽屉后断线并恢复，或收到跳版 | 列表和打开的详情均回读，抽屉可关闭，无 `refreshIfOpen is not a function` |
| 先发列表请求，后收到详情 v3，再放行旧列表 v2 | 行与抽屉都保持 v3，不恢复旧状态，重投 v3 也不降版 |
| v3 回读失败，再投同一帧，然后用户点击重试 | v2 有待确认提示，重试后显示 v3，重复帧不产生重复事件 |
| A 与 B 同时更新、编辑筛选未提交、仅查进行中、当前行变为结束或 404 | A、B 互不取消。草稿不生效。行、总数与补位按已提交筛选一致 |
| 缺功能权、服务端 403、撤权、同令牌换用户、请求尚在途、路由缓存恢复 | 无越权请求或跨会话残留，旧回包不覆盖新用户。恢复权限后只建一条流 |
| 国标瞬时、无可信时间、UNKNOWN、同源两条事件 | 空值不补零或当前时间。无虚构时长。A 结束不改变 B，桌面和窄屏都可操作 |

## 6. 二期　ONVIF 正式采集

**单独签收**　这一期从设备协议响应开始，经过平台系统订阅、租约和状态转换，最终复用一期的 HTTP、SSE 与事件页。不能用临时诊断面板、手动拉取或给测试状态机喂数据替代正式采集。

### 6.1 先交接无损客户端　⑫

1. 保留 `onvif-client` 现有 `pull`、`pullDetailed` 和对外模型。新增版本化的无损读取方法及 `GetEventProperties` 能力。冻结 SOAP Action、端点、命名空间、请求与响应、Fault、超时、续租、释放、旧接口兼容和制品版本。
2. 每条通知保留主题段的命名空间 URI、原始本地路径、`PropertyOperation`、时间、按顺序且可重复的 Source、Key、Data 各项，以及确实存在的稳定通知标识、关联标识、序号及作用域。禁止先转单值 Map。超过预算时显式拒收，禁止先截断再交给平台。
3. 校验 [V1 无损输入](https://github.com/lunasaw/voglander/blob/0e5577d85bf89418ec7548b9061cf9e3160aef92/docs/contracts/device-event/v1/README.md#L67-L91) 和 [编码预算](https://github.com/lunasaw/voglander/blob/0e5577d85bf89418ec7548b9061cf9e3160aef92/voglander-manager/src/main/java/io/github/lunasaw/voglander/manager/event/DeviceEventCanonicalCodec.java#L36-L56)。只认 `http://www.onvif.org/ver10/topics` 下的 `RuleEngine/CellMotionDetector/Motion → IsMotion`、`VideoSource/MotionAlarm → State`。未绑定前缀只接受规范允许且由本订阅能力查询确认的 `tns1`，不能仅按短名推断。布尔值先按 XML 规则折叠空白，再严格校验单值。重复身份项保留并规范排序，动态 Zone 不进入身份。
4. 协议仓用内存 SOAP 替身对照两个主题、前缀等价、未知 URI、属性缺失、重复项、多值、超限、超时和释放。平台拿到指定制品后独立核对适配。仅升级版本号或放开 [OnvifV1IngestionGate](https://github.com/lunasaw/voglander/blob/0e5577d85bf89418ec7548b9061cf9e3160aef92/voglander-service/src/main/java/io/github/lunasaw/voglander/service/event/OnvifV1IngestionGate.java#L46-L67) 都不满足交付条件。

### 6.2 再交付平台系统订阅　⑬

**部署单元**　沿用已登记设备及既有凭据读取入口，按站点和设备登记建立系统级 PullPoint。一个设备订阅可以覆盖多个来源，每个具体来源只接受唯一有效租约。临时 [OnvifEventService](https://github.com/lunasaw/voglander/blob/0e5577d85bf89418ec7548b9061cf9e3160aef92/voglander-web/src/main/java/io/github/lunasaw/voglander/web/api/onvif/OnvifEventService.java#L25-L46) 继续独立，临时订阅结果对三张业务表写入为零。

**持久模型建议**　平台侧增加独立的订阅租约表，暂名 `tb_event_subscription_lease`，不改变 V1 三表 68 列。建议按站点和设备登记唯一持有，记录当前持有节点、不可复用的递增订阅代次、版本、到期时间、状态、主题能力绑定、更新时间和必要的安全引用。子来源经登记身份关联同一持有者。租约、源指纹与持久来源 ID 的绑定及故障恢复须在三库迁移评审中定版。租约记录不存设备明文密码、原始 SOAP 或带凭据的 URL。

| 阶段 | 处理 | 必须拒绝或恢复的情形 |
|---|---|---|
| 获取 | 通过唯一键及条件更新领取登记租约，使用统一的到期判定。外部 SOAP 不在数据库事务内执行 | 多节点竞争仅一方获权。过期、节点或代次不匹配不能继续写入。旧节点不能续租或释放新节点的租约 |
| 建立 | 获权后获取能力并建立 PullPoint，将成功确认的主题集合与该代次绑定。能力缺失时释放或停用并诊断 | 创建超时、能力不符或租约已被接管时不进入采集中状态，尽力释放本代资源 |
| 首包 | 按登记和规范来源指纹核验租约，首建前无需伪造来源 ID。已有来源经 `sourceId` 回查同一登记，显式区分两种查找键 | 修正 [现有混用查找键](https://github.com/lunasaw/voglander/blob/0e5577d85bf89418ec7548b9061cf9e3160aef92/voglander-manager/src/main/java/io/github/lunasaw/voglander/manager/event/DeviceEventManager.java#L506-L524) 和 [空租约实现](https://github.com/lunasaw/voglander/blob/0e5577d85bf89418ec7548b9061cf9e3160aef92/voglander-manager/src/main/java/io/github/lunasaw/voglander/manager/event/EventRegistrationIdentityManager.java#L59-L63)。不得用通配租约放行 |
| 拉取与续订 | 本机单订阅串行拉取，按设备终止时间预留续期窗口。限制等待、批次、退避和并发。只让持有者续租。HTTP 成功但空消息只更新健康信息 | 在事务内按持有者、代次、当前有效期、采集代次和登记二次校验。处理延迟时不能仅凭收到消息时未过期就放行。拉取前后的代次不一致则丢弃旧结果 |
| 中断与易主 | 先隔离旧代，再对受影响来源幂等提交中断，递增 `capture_epoch`，旧活动事件转 UNKNOWN。新持有者完成遗留中断后才开放新代数据 | 中断处理中进程退出可继续，重复执行不重复加版本。旧代中断不能关闭新激活。明确离线、续租失败、代次切换进入缺口，空拉取不进入缺口 |
| 停用 | 停新拉取，取消本代任务，按代次释放本机订阅和所有权。主动停用导致连续观测终止时先处理缺口 | 保留历史、去重凭据和旧授权。释放失败留脱敏诊断，不能在无证据时写结束时间 |

**状态验收**　沿用 [V1 状态机](https://github.com/lunasaw/voglander/blob/0e5577d85bf89418ec7548b9061cf9e3160aef92/docs/contracts/device-event/v1/README.md#L174-L209)，适配层只提供事实。`Initialized` 建立基线，不补造开始。`Changed` 的明确新真值创建或推进 ACTIVE，可信且有序的假值只结束对应事件。`Deleted` 触发来源缺口，不写通知明细。激活、等价重放、新观测、恢复的版本应为 1 → 1 → 2 → 3。UNKNOWN 只能在同次标识和可比较的跨间断顺序成立时续接。A 未知与 B 活动并存时，A 的恢复不得修改 B 或把来源基线改成假。

**启用条件**　无损 SDK、能力绑定、跨节点互斥、失租拒写、缺口恢复、登记与授权、两主题正反例全部通过后才允许按经核准的设备范围启用。无稳定策略或先后证据的设备保持拒收或未知，不能用拉取次数代替序号。与国标同机上报仍是两条独立来源记录。

## 7. 实施次序与拆分

下面是建议的交付单元和分工，不代表已经创建工单或 PR。先把原失败固化为测试，再做最小实现。协议、共享契约和业务分开评审。

| 单元 | 负责人及改动范围 | 前置依赖 | 交付判据 |
|---|---|---|---|
| A0 共同基线 | 平台、前端、协议。确认第 1.1 节，列输入差异，登记旧版失败，准备缺失样例 | 当前基线 | 可追踪的输入版本、摘要、影响接口和回退点。复用与新增场景逐项标清 |
| A1 国标接收上下文 | Sip-Proxy 与平台集成。最小兼容扩展、首个异步点前的绑定及对照测试 | A0 的协议边界 | 同号重用与排队旧消息可识别，旧回调不重复，交接准确制品。无法证明时明确哪些设备不能上线 |
| A2 登记和管理入口 | 平台。站点预检、资产对账、时区、换代、ACL 写入与审计 | A0 的授权和时区取舍 | 新装和存量可操作，补登记重跑无副作用，变更可核对，历史权限隔离 |
| A3 菜单和升级 | 平台。三库种子、增量、菜单接口和角色绑定 | A0 的菜单树样例 | 真实菜单生成链正确，重跑不扩权。原有设备入口及用户数据不变 |
| A4 国标写入 | 平台。归一化、去重策略、事务复核、队列与失败结果、日志 | A1、A2。先用同版替身开发 | 旧通知零错归、接收时间不漂移、重传只记一次、旧告警原行为保留 |
| A5 查询和推送 | 平台。分页单语句、授权边界、真实提交与回滚断言、清理互斥 | A0，可独立用测试登记和 ACL | 同请求一致、越权不可见、提交前零帧、投递失败可回读，危险多节点组合不清理 |
| A6 前端恢复 | 前端。连接、会话、列表与抽屉共享读取、双视口回放 | A0 的相应共享输入，独立于后端服务 | 第 5.3 节全部通过，无跨用户残留、漏订阅、旧版本覆盖或重复建连 |
| A7 一期签收 | 各仓开发自验、独立 QA 和交付负责人 | A1–A6 | 以实际候选和同版输入核验一期范围，逐项记录受限设备与未验证环境，不把 ONVIF 正式采集写成已完成 |
| B1 无损客户端 | Onvif-Proxy。能力获取、原始字段、有序重复项、边界与兼容 | 独立原生契约，可与一期并行设计 | 新旧 SDK 对照和协议样例通过，制品可供平台验证 |
| B2 平台采集 | 平台。租约增量、系统任务、能力绑定、故障接管、按范围启用 | A2、A4 的通用身份与事务能力，B1 | 默认安全关闭。双节点争用、旧代拒绝、重启、缺口和资源释放通过 |
| B3 完整 V1 签收 | 平台、前端、协议与各仓独立 QA | A7、B2 | 完成二期和跨期用例、对应方言证据，核对 43 项，按实际结果声明支持范围 |

**优先级**　按错归和越权风险，先做 A1、A2、A4 的身份与权限验证。同时完成 A3 的入口和升级。A5、A6 必须在一期验收前完成，不能把列表和恢复问题交给二期。首个合成样例要贯通“登记 → 可信接收 → 一条已提交事件 → 授权分页和详情 → 提交后提醒 → 重连与撤权”。

**可并行关系**　A1、A2、A3、A5、A6 按各自已明确的输入并行。A4 不能绕过身份上下文验收。B1 不阻断一期。若只发布一期，清单保留 B1–B3 和跨期未完成部分。

## 8. 43 项验收如何分期

按[规格 E01–E30](https://github.com/lunasaw/voglander/blob/0e5577d85bf89418ec7548b9061cf9e3160aef92/docs/contracts/device-event/v1/README.md#L428-L472) 和 [D01–D13](https://github.com/lunasaw/voglander/blob/0e5577d85bf89418ec7548b9061cf9e3160aef92/docs/contracts/device-event/v1/README.md#L731-L749) 分配工作。这里的“分期”描述应验范围，前一份核查报告的“已有证据、已见缺口、待正式采集、部分验证”描述当时证据，两者用途不同。

“一期”覆盖国标和共用能力。“二期”依赖正式 ONVIF。“跨期”必须分两次验收，先交付一期列，二期补齐后一列，禁止整体提前勾选。未列新增断言的阶段保留关联回归。D 项均按规格分别记录 SQLite、MySQL、PostgreSQL 的验证状态。

| 编号 | 分期 | 责任单元 | 一期验收 | 二期补验 |
|---|---|---|---|---|
| E01 | 一期 | A1、A2、A4 | 国标方法 5 和嵌套类型 2 只建一条瞬时事件，两个时刻正确，排队不改接收时间 | — |
| E02 | 一期 | A4 | 同报文重复及并发仅同一 ID、版本 1、一次创建提醒 | — |
| E03 | 一期 | A4 | 错方式、缺 Info、仅描述、历史回复均无新事件。原告警分支照常执行 | — |
| E04 | 二期 | B1、B2 | — | 两种完整主题各建一条可区分来源的 ACTIVE |
| E05 | 二期 | B2 | — | 等价重放不变，新观测推进到 v2 |
| E06 | 二期 | B2 | — | 可信恢复使原 ID 变 ENDED v3，结束和时长正确 |
| E07 | 二期 | B2 | — | 再激活新建独立 ID，旧终态不动 |
| E08 | 二期 | B1、B2 | — | 初始真及反复同步不补造开始，初始假后明确激活才新建 |
| E09 | 二期 | B2 | — | 空拉取不变，确认离线后转 UNKNOWN，无结束时间和时长 |
| E10 | 二期 | B1、B2 | — | 可靠 ID 和顺序下允许时间回退到接收依据。无序恢复不关闭事件 |
| E11 | 跨期 | A4、B2 | 新进程重放已提交国标触发，原 ID、版本和发布次数不变 | 重启重放已结束事件的旧激活，保持终态 |
| E12 | 跨期 | A2、A4、B2 | 不同设备、通道独立记账，模糊 NVR 通道拒收 | 同设备不同规则、协议、主题分离，模糊恢复不关闭任何候选 |
| E13 | 一期 | A2、A3、A5、A6 | 401、403、部分通道权、详情 404、总数与逐帧撤权一致，页面清理有效 | — |
| E14 | 二期 | B2 | — | A 中断后 B 激活，旧代恢复不得改变 A 或 B |
| E15 | 跨期 | A4、A5、B2 | 事件失败不阻断旧告警，旧告警重试不重复写事件。查询、确认、开关、级联、原推送不变 | 同源告警确认和事件结束按两种顺序交叉验证，互不改写 |
| E16 | 一期 | A4 | 一秒内两次可区分触发加一次重传，结果两条，无结束时间 | — |
| E17 | 二期 | B1、B2 | — | 恢复早到不重开，属性删除置未知，非法值拒收 |
| E18 | 跨期 | A4、A5、A6、B2 | 失败不发布，重试幂等。丢帧、重帧、重连与回读失败可恢复 | 正式持续事件跳版后列表和打开的详情收敛 |
| E19 | 一期 | A5、A6 | 过滤、同刻排序、时间窗、空页、超末页、类型及详情正确。插入竞争下总数与明细一致 | — |
| E20 | 二期 | B2 | — | 重连真快照不续接。有可信同次证据的明确恢复可结束原记录，否则仍未知 |
| E21 | 一期 | A5、A6 | HTTP 非法字段、显式空值、未知参数、类型、范围及凭据位置严格校验。失败无副作用 | — |
| E22 | 二期 | B1、B2 | — | URI、前缀、操作、布尔值、空白和多值规则以原始输入验证 |
| E23 | 二期 | B1、B2 | — | 稳定来源与动态字段分离，重复保留，超限或含凭据的输入拒收并脱敏 |
| E24 | 跨期 | A2、A4、B2 | 首包不能自行选择策略，缺字段不降级，清理前冲突可辨，清理后仍幂等 | 验证三种 ONVIF 策略在重连和重启后保持固定 |
| E25 | 二期 | B2 | — | 新代次新序号作用域建立基线，旧代拒绝，无证据不续接 |
| E26 | 二期 | B2、B3 | — | A 的恢复只结束 A，B 仍活动、基线不变。冲突激活不改变状态 |
| E27 | 跨期 | A1、A2、A4、A5、B2 | 改名不换代。同号换设备、换通道、迟到通知、历史查询及授权隔离全部通过 | ONVIF 设备归属、凭据或端点变化，旧租约失效，旧身份不得写新来源 |
| E28 | 跨期 | A1、A4、A5、A6、B2 | 入队失败、提交前回滚、提交后投递失败和故障重启分开验证，零虚假成功 | 拉取后进程退出、接管与旧消息重放，验证中断和恢复 |
| E29 | 跨期 | A4、A5、B2 | 国标同源首建、同键冲突、有界重试、耗尽无新提醒 | 持续事件的并发激活、更新、恢复与租约竞争 |
| E30 | 一期 | A5、A6 | 多节点 local 拦截，Redis 模式投递受权、会话失效和丢帧后回读均通过隔离测试 | — |
| D01 | 一期 | A3、A5 | 三张事件表 22/28/18 列，3 主键、5 唯一、3 外键、12 CHECK 及索引，逐库核验 | 租约表单独核验，不计入事件三表 |
| D02 | 一期 | A2、A4 | 设备级空通道并发首建唯一，错站点、协议、策略、通道组合拒绝 | — |
| D03 | 二期 | B2 | — | 同源最多一条 ACTIVE，结束后再激活创建新记录 |
| D04 | 一期 | A4、A5 | 同键并发和写通知前故障不留半笔结果，重试只成功一次 | — |
| D05 | 跨期 | A4、A5、B2 | 错误来源引用、非法组合与错误版本不落库 | 合法快照只写基线、凭据，无事件 |
| D06 | 一期 | A4、A5 | 三库对照同毫秒异纳秒、缺时间、等价偏移、时间窗和顺序 | — |
| D07 | 一期 | A5 | 仅裁剪严格过期十列明细，守住截止点、回跳与并发重跑 | — |
| D08 | 跨期 | A4、A5、B2 | 裁剪后国标重发不增记录、不回填明细 | UNKNOWN 续接仍需可比顺序和同次证据 |
| D09 | 一期 | A5 | 暂停、非法配置、变更周期、中断后继续、互斥及失锁保护 | — |
| D10 | 一期 | A4、A5 | 非法 ID、NUL、空白、非法日历、超精度、非法序号由应用拒绝，三库分类一致 | — |
| D11 | 一期 | A4、A5 | 首建冲突、死锁、序列化失败和 BUSY 按方言验证，固定锁序，只重试本事务 | — |
| D12 | 二期 | B1、B2 | — | 无损输入违规时三表零变更，脱敏诊断与指标可核 |
| D13 | 跨期 | A5、A6、B2 | 存储纳秒、HTTP 毫秒，国标结束时间和时长均空 | 跨毫秒边界的持续时长按两个 HTTP 时间相减，不可信时为空 |

## 9. 验证、启用与回退

### 9.1 必跑验证和签收方式

| 范围 | 开发自验与独立 QA 的最小证据 |
|---|---|
| 后端 | 先用 `python3 -B scripts/backend-regression/shared_contract.py` 核对锁。按实际工单维护 `.github/backend-tests/<Issue号>.json`，按改动选到方法。用 MockMvc、临时 SQLite、可控时钟和协议替身走真实校验、事务、序列化和回读。不得用预制响应代替被测逻辑 |
| 菜单、登记、ACL | 扩展 [菜单升级](https://github.com/lunasaw/voglander/blob/0e5577d85bf89418ec7548b9061cf9e3160aef92/voglander-web/src/test/java/io/github/lunasaw/voglander/repository/config/BusinessTaskMenuMigrationHttpTest.java#L63-L94)、[登记](https://github.com/lunasaw/voglander/blob/0e5577d85bf89418ec7548b9061cf9e3160aef92/voglander-web/src/test/java/io/github/lunasaw/voglander/manager/event/EventRegistrationIdentityManagerTest.java#L80-L114)、[权限](https://github.com/lunasaw/voglander/blob/0e5577d85bf89418ec7548b9061cf9e3160aef92/voglander-web/src/test/java/io/github/lunasaw/voglander/manager/event/EventResourceAclManagerTest.java#L102-L138) 和 [HTTP](https://github.com/lunasaw/voglander/blob/0e5577d85bf89418ec7548b9061cf9e3160aef92/voglander-web/src/test/java/io/github/lunasaw/voglander/web/api/event/DeviceEventHttpContractTest.java#L411-L472)。补维护工具预览、相同输入重跑、并发版本变化、错误站点、撤销与反向授权验证 |
| 入站和事务 | 扩展 [国标接入](https://github.com/lunasaw/voglander/blob/0e5577d85bf89418ec7548b9061cf9e3160aef92/voglander-web/src/test/java/io/github/lunasaw/voglander/intergration/wrapper/gb28181/handler/Gb28181MotionSignalIntegrationTest.java#L157-L181)、[事务和状态机](https://github.com/lunasaw/voglander/blob/0e5577d85bf89418ec7548b9061cf9e3160aef92/voglander-web/src/test/java/io/github/lunasaw/voglander/manager/event/DeviceEventStateMachineAndTxTest.java#L743-L812)、[SSE](https://github.com/lunasaw/voglander/blob/0e5577d85bf89418ec7548b9061cf9e3160aef92/voglander-web/src/test/java/io/github/lunasaw/voglander/web/api/sse/DeviceEventSseContractTest.java#L581-L611)。新用例应在正确写事务内注入提交前故障，核实已执行预期步骤、三表均回滚、桥接零帧。另测提交后总线抛错但数据存在 |
| 存储和清理 | 扩展 [查询与存储](https://github.com/lunasaw/voglander/blob/0e5577d85bf89418ec7548b9061cf9e3160aef92/voglander-web/src/test/java/io/github/lunasaw/voglander/repository/event/DeviceEventSchemaContractTest.java#L379-L405)、[清理](https://github.com/lunasaw/voglander/blob/0e5577d85bf89418ec7548b9061cf9e3160aef92/voglander-web/src/test/java/io/github/lunasaw/voglander/service/event/DeviceEventSignalRetentionTest.java#L107-L137)。在隔离副本按 [DB-01](https://github.com/lunasaw/voglander/blob/0e5577d85bf89418ec7548b9061cf9e3160aef92/docs/development/data-rules.md#L40-L50) 核对空库、非空缺表、正常升级、重复升级、中断和恢复。三库证据按 D 项分别记录，SQL 摘要、拼接测试不能替代方言运行 |
| 页面 | `pnpm test:offline` 后定向跑 API、事件流、数据和页面 Vitest。`pnpm test:pages DeviceEventList` 分别覆盖 1440×900 与 390×844，实测真实抽屉包装、请求次数、滚动和焦点、时序与清理。PR 标明 `Page-ID: DeviceEventList`。新增或改动登记组件时另跑对应组件回归。像素比较不作为功能签收条件 |
| 协议 | SIP 按修改模块运行固定报文、会话隔离、旧监听器和对应分层检查。ONVIF 运行内存 SOAP 契约和客户端定向测试，核对新旧构造、命名空间、续期、错误及释放。每个制品升级另在平台消费点验同一组输入 |

**需单独核实的既有记录**　旧冻结清单的快照待安装状态与后续双仓合入分开保存，另附实际交接回执。复核前端历史在线取数失败及后续成功记录、后端 #534 测试文件扫描提示的处置状态。依据当前候选的必需检查判断，不能把历史告警直接定性为泄露或用历史绿色结果代签。

**回滚验证**　旧 SSE 回滚用例在外层写事务内开启独立写事务。前次对照发现，内层已经返回 `RETRYABLE_FAILURE`，因此零帧不足以证明成功写入后被回滚。保留锁竞争用例，补同一事务内的明确失败点和成功对照，禁止删断言或仅提高超时。

**签收粒度**　各仓开发自验与独立 QA 分开记录实际候选完整 SHA、共同输入版本和 SHA-256、选测依据、应跑/实跑/通过/失败/跳过/未覆盖、回执和回退版本。候选移动后重核差异。输入不一致、空选、漏跑、关键断言缺失或必验失败，不能签收对应范围。线上 CI、代码评审和现场部署单列，历史自验不能代替新候选审批。

### 9.2 从干净安装到发布的验收演练

1. **预检**。核对待部署方言、现有数据、固定站点、节点模式、依赖坐标、配置差异及备份恢复点。旧库无法识别时停下并保留原库。仅空库使用全量种子，旧库只走增量。已有 [1.0.48 前置三表](https://github.com/lunasaw/voglander/blob/0e5577d85bf89418ec7548b9061cf9e3160aef92/sql/migration/1.0.48-EVENT-PLATFORM-PREREQUISITES.md#L1-L13) 和 [1.0.49 事件三表](https://github.com/lunasaw/voglander/blob/0e5577d85bf89418ec7548b9061cf9e3160aef92/sql/migration/1.0.49-DEVICE-EVENTS.md#L1-L12) 逐项核实后再补菜单。
2. **设置范围**。选一个明确站点、一个设备和两条可分辨通道作为合成样例，准备管理员、仅通道 A 用户、有功能无资源用户和缺功能用户。预览并补登记，确认时区，分配菜单和资源，复核另一通道及设备级事件不可越权读取。
3. **验证写入和历史**。同一条有效触发重放两次，仅一条事件和一次创建提醒。换代并重登通道后放行旧排队消息，不能给新登记增加任何记录。新授权用户不能借同号读旧数据，旧授权用户只能按历史权限读取。
4. **验证恢复与撤权**。在首读和建连间、详情打开时、旧列表延迟时分别制造变化。验证当前页、总数、详情和版本，撤权后逐帧拒绝，HTTP 回读不泄露。根据上线范围分别记录本地与多节点模式。
5. **按范围签收**。一期先交付国标与通用页面。二期先部署已审核的独立租约增量，保持采集关闭，核验 SDK、能力、选主和中断恢复后按明确登记范围启用。发布前保留原 GitHub 必需检查，三库运行实证或真实环境需按授权范围单列，不自动启动公共服务。

### 9.3 回退与停止条件

| 异常 | 立即动作 | 数据及恢复要求 |
|---|---|---|
| 发现旧消息错归、越权或授权范围扩大 | 停止受影响的 V1 采集或读取，撤销错误的资源规则并使相关会话重新鉴权。仅隐藏菜单不构成数据隔离 | 保全脱敏证据和原记录，不自动改历史来源或批量删除。核对受影响范围，恢复到已验证的兼容版本后再开 |
| 入口或页面回归 | 回退前端构建及本批新增的可见性关联，必要时暂时收回入口 | 后端保留只读契约和历史，原设备入口继续可用。已有人工定制菜单和权限不得覆盖 |
| 登记、时区或策略配置错误 | 停止本批应用，按回执核验已完成项，按现有授权流程纠正 | 时区或身份已换代时走新的受控换代，不能复活旧会话、回写原事件时间或复制旧 ACL |
| 数据迁移失败 | 停止后续写入。可事务回滚则回滚，MySQL 核实隐式提交残留。只按备份和已审查步骤恢复 | 禁止清表或让非空库执行全量脚本。SQLite 保留原文件，恢复后逐项比对主键、资产、用户、菜单、关联和历史 |
| SSE 或清理异常 | 按现有 `voglander.event.sse.enabled` 停事件投递，或取消清理天数暂停裁剪 | 推送开关不能停止入库。历史继续按 HTTP 回读。已裁剪明细不重建，保留凭据和事件 |
| ONVIF 失租、能力不符或重复消费 | 停正式采集、处理观测缺口、释放本代任务与订阅，然后回退平台适配及对应 SDK | 保留租约代次和历史。活动事件进入 UNKNOWN，不补造结束。国标和旧临时诊断不受影响 |

**回退能力也要交付**　现有事件 SSE 开关只管投递。一期 A4 拟增仅控制国标 V1 写入的 `voglander.event.gb28181.ingestion-enabled`，默认保持既有启用意图，仍需站点、可信身份与策略全部满足。该配置尚未实现，名称待评审核定。关闭时在执行写入前再次判定，旧告警、历史查询和其他协议不受影响。不能把关闭推送、删除站点配置或回滚整个 SIP 服务当成等效操作。上线与回退步骤均为预案，本次不执行。
