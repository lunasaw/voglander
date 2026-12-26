# 设备感知事件 V1.0 安装核对与回退手册

适用范围为 [实施方案](device-event-v1-closure-plan.md) 两期的 `motion.detected`。本手册配合 [冻结规格](../contracts/device-event/v1/README.md)、[本地登记与资源授权](device-event-v1-maintenance.md)、[系统订阅约定](device-event-v1-subscription.md) 使用。所有示例采用合成身份，列出的操作供变更审批后执行。离线候选不授权部署、开启设备采集或接触生产数据。

## 先核实输入

| 输入 | 核实方式 |
|---|---|
| HTTP、页面及事件流 | 平台与前端均核对原始 contract.json 及 lock.json 字节。当前共同输入为 `vog-shared-2cc17605c90074e8`。缺少的菜单及回放规则需要从 Apifox 同一版本导出、脱敏、两仓校验并独立交付。正式场景未通过前保留原有兼容约定 |
| 国标 | 平台从 1.8.10 升级到同组 1.8.13-event-v1-SNAPSHOT。核对 [协议与接收条件](../../voglander-web/src/test/resources/protocol/device-event/v1/gb28181/README.md)、该目录的 SHA256SUMS、7 个依赖 JAR 在隔离仓及应用包内的摘要 |
| ONVIF | 平台从 0.1.2 升级到 0.1.5-event-v1-SNAPSHOT。核对 [无损输入](../../voglander-web/src/test/resources/protocol/device-event/v1/onvif/README.md) 和 [兼容输入](../../voglander-web/src/test/resources/protocol/device-event/v1/onvif-compat/README.md) 两套清单、客户端与父 POM 以及包内唯一的 onvif-client JAR。临时诊断与正式采集分开 |

构建按 Sip-Proxy 和 Onvif-Proxy 分别选测、同一隔离 Maven 仓安装、平台离线打包并检查 BOOT-INF/lib 的顺序执行。平台源码和 POM 不包含外部 SDK 的实现。SNAPSHOT 为本地候选坐标，跨环境使用前须复核对应源提交、POM、实际 JAR 和兼容性。前端保持独立构建，页面标识为 `DeviceEventList`。

## 迁移和授权顺序

1. 核对目标站点、节点数量、数据库方言、迁移历史、当前采集状态、部署版本与备份恢复点。停止相关写入，使用数据库一致性备份，包括角色和菜单、设备与通道、原告警、历史事件和授权。备份须能在独立环境恢复。SQLite 使用一致性备份或在所有连接关闭、日志已安全合并后保存完整文件。
2. 全量种子仅用于空库。非空库按实际方言及已应用历史运行 [增量](../../sql/migration)。1.0.48 建立登记与授权前置表，1.0.49 建立事件三表，1.0.50 升级菜单和角色，二期依次应用 1.0.51 订阅租约、1.0.52 属性删除顺序、1.0.53 跨范围删除时刻、1.0.54 同一来源在各可信范围内的有效序号。四项都必须先于系统订阅启用。SQLite 随应用初始化核对结构并执行已识别的待补步骤，结构与菜单数据分别记账。避免手工伪造历史或重复运行初始化器已经接管的增量。核对站点已有的 ONVIF 资产、信任、凭据及网络配置表也已按各自路径升级。
3. 复查事件三表 22、28、18 列，主键、外键、检查约束、唯一键和索引。核对 `tb_event_subscription_lease` 的注册归属、主键、租期和持有者。核对 `tb_event_subscription_deletion` 的来源外键、来源与序号作用域主键、来源与状态版本唯一约束。核对 `tb_event_subscription_clock` 的复合外键、时刻与实际来源版本。增量只能带入旧删除行尚存的可信时间，不能还原早期试用中覆盖掉的时间。存疑时先隔离已试用的设备并核查备份。以上增量均不改变原三表。非空库缺表、历史不识别、结构冲突或菜单占位冲突时停止，核对备份及迁移历史。SQLite 的临时验证结果不覆盖 MySQL 8.4、PostgreSQL 17。
4. 核对 `Device` 下的 `DeviceEventList`，路径 `/device/events`、组件 `/device-event/list`、功能码 `Device:Device:Query`。缺项时预留 500、503，已有符合约定的父子使用实际主键。首次为启用的系统管理员补入口及父级关联。重复升级保留人工撤权。对每个受影响节点核实缓存，SQLite 实际迁移后自动清理，外部增量可显式设置一次 `voglander.event.refresh-menu-cache=true` 并在验证后撤掉。菜单与 `/auth/codes` 用同一会话复查。
5. 固定 `voglander.site-id`。站点管理员确认对象与范围，运维通过[维护命令](device-event-v1-maintenance.md)执行盘点、预览、核对预期版本、应用、回读。按角色授予范围并处理用户例外，默认无资源权，拒绝优先。设备与通道按各自登记代次核验，不能从入口或功能码推断可读范围。改名、退役、同号重登和重新授予历史资源分别核对。使用确定的 IANA 时区，报文自带偏移优先，未知不得补服务器时区。

### 核查登记的变更

- 连续两次仅改设备或通道名称，再查扩展信息、设备登记、通道登记、历史资源授权和下一条合法触发。现有更新请求无法区分未传扩展和显式空值，这两种输入均保留原扩展。显式提交非空扩展内容时核对实际序列号。确认物理设备已更换时，即使端点、名称和编号未变，也要按维护手册执行换代，核对原会话失效。
- 更换相机节点或端点、更新设备信任身份、替换实际生效的凭据规则后，重新盘点并按新登记和版本核准。不会复制历史授权。仅修改显示名时，历史事件保留原名，之后新建事件使用新名。
- 站点缺失或错配时禁止登记、采集和发放权限。已有登记的实物发生变更时，系统仍须撤销被替换的登记，防止配置恢复后原会话重新可用。若父子登记表不完整且涉及有效登记，先停止相关变更并从备份核验修复。不得通过换一个站点或删除残表绕过保护。

## 先以关闭采集的配置预检

以下为绑定格式，站点、相机、ID、版本、字段名和范围须以本站盘点和设备能力为准。删除不用的主题和设备，未批准任何设备时省略 `devices`。全局网络白名单和凭据仍由既有管理入口及部署密钥维护。

```yaml
sse:
  type: local
voglander:
  site-id: site-a
  event:
    deployment-mode: single-node
    sse:
      enabled: true
    gb28181:
      ingestion-enabled: false
    onvif:
      enabled: false
      site-id: site-a
      workers: 2
      devices:
        - camera-id: one
          registration-id: '00000000000000000000000000000001'
          auth-version: 1
          cell-motion:
            strategy: on1-seq
            source-names: [Rule, VideoSourceConfigurationToken]
            key-names: [Rule]
            sequence-scopes: [counter-1]
            notification-scope: notices-1
            correlation-scope: movements-1
            reset-safe: true
          motion-alarm:
            strategy: on1-time
            source-names: [VideoSourceToken]
```

- 国标写入开关 `voglander.event.gb28181.ingestion-enabled` 默认开启，示例预检显式关闭。核实可信会话、父子登记、时区和授权后才能在批准范围内采集。现有接收路径要求 JAIN-SIP RI 1.3.0-91 默认 OIO、可重入监听器、无 TCP 解析后线程池、已安装输入观察器的直接独占 TCP 连接、同连接认证的 REGISTER 和已提交绑定。UDP、无口令兼容放行、缺失首收证据、复用连接无法证明归属、未登记或失效的会话只能走原兼容路径。重新登记后用新代次接收。旧消息不能借用新代次。
- 国标普通来源固定 `gb1`。方式 5、嵌套类型 2 和可核验的 SN、设备时间均须满足要求。报文自称通知 ID 不会开启 `id1`。原告警、录像与播放入口保留，停止 V1 推送不改变写入开关。
- 正式 ONVIF 默认关闭。将 `voglander.event.onvif.site-id` 与全局站点对齐。使用盘点中的 `onvif-<camera-id>` 及其当前 32 位小写十六进制登记 ID 和有效版本。核验部署的 `voglander.onvif.allowed-subnets` 与管理端允许范围、独立密钥 `voglander.onvif.credential-key`（外部注入，Base64 解码后 32 字节）、节点、设备端点、可信厂商和序列号、匹配的凭据规则以及同源事件地址。凭据不得写入采集列表、原始报文、诊断或回执。无需开启自动发现或旧告警桥接。页面临时订阅保持独立。
- `cell-motion` 与 `motion-alarm` 可单独配置。按能力批准稳定的 Source、Key 名称，重复项保留，Zone 只作诊断。无任何身份字段时，仅允许经确认的设备级单一属性并显式设置 `device-wide: true`。需要通道映射时，在该设备的 `channels` 数组中逐项指定 `name`、`value`、`channel-id`、`registration-id`、`auth-version`，采用通道登记 ID 与有效版本。所有映射使用同一标识名，该名属于每个获准主题的 `source-names`。不猜测通道，不以父设备版本代替通道版本。
- `id1` 要求稳定通知 ID 及核准的 `notification-scope`，`on1-seq` 要求 `sequence-scopes` 与可靠十进制序号，`on1-time` 要求可信设备时刻。用 `correlation-scope` 约束同次移动标识。只有序号确有跨中断复位边界时才可批准 `reset-safe`。不得逐包降级。策略摘要不符时停止并核对历史批准范围，不能修改租约行绕开检查。
- 线程数 `workers` 为 1–16，默认 2。本版启用时每线程最多配置 4 台，单进程最多 64 台，默认上限 8 台。按 45 秒本地持有者租期及单次请求时限预留调度窗口。初建订阅涉及多次请求，网络与数据库耗时仍可能导致失租。按实测时延分批启用，超时拒写。单次拉取等待 3 秒、最多 32 条。确认能力、创建、同步和重新核验完成后才接收。超量响应单独诊断并退避，不能延长设备端有效期。
- 单节点可用 `sse.type=local`。多节点设置 `voglander.event.deployment-mode=multi-node`，启用事件 SSE 时要求 `sse.type=redis` 且实际加载 Redis 事件总线。每帧重查会话、功能与历史资源权。关闭事件 SSE 后，多节点没有可用跨节点锁仍不得清理。清理天数 `voglander.event.signal-detail-retention-days` 默认不设，确认保留期后再给正整数。间隔、批量和单轮时限默认 15 分钟、500、30 秒，只裁剪严格过期的十列明细，保留去重、来源与事件。

## 分期核验与停止条件

1. 先核实一期。管理员、仅通道 A、有功能无资源、缺功能四类用户分别检查菜单、功能码、列表总数、详情和 SSE。相同触发两次只产生一个事件。换代后重放旧消息不得归给新登记，历史授权按原登记复核。浏览器首次连接、重连与返回均主动回读。感知失权时立即清空，不承诺服务端静默撤权后在固定秒数内清空。
2. 二期先保持关闭，确认扩展 SDK、租约与删除顺序迁移、设备能力、同一登记跨节点互斥、过期拒写、故障接管和两主题正反例。按批准名单启用 `voglander.event.onvif.enabled`。观察每台的最后成功拉取、连续失败、拒绝与重复数量、租期和代次。策略错配与失租应能区分，空拉取不能结束事件。核对激活、等价重放、更新和恢复对应版本 1、1、2、3。缺口转 UNKNOWN，不补终止和时长。
3. 错归、越权、菜单授权意外扩大时立刻停止相关入口并撤销错误资源规则，重新鉴权，保存脱敏证据。关闭国标 V1 写入或单独关闭事件 SSE。页面问题回退前端构建和本批入口关联，保护人工配置。停止清理时取消保留天数，已清除明细不回填。配置变更使用部署的正常重启流程，勿假设动态热更新。
4. ONVIF 停用时停止新拉取，允许持有者隔离、分批处理受影响来源、释放本代并尝试退订。停用部署仍保留站点配置供过期租约扫尾。多个节点逐一确认没有继续采集的持有者。若进程异常退出或处理中断，使用同时识别 1.0.51 至 1.0.54 的兼容版本接管，复核 GAPPING 进度、UNKNOWN 和 RELEASED 状态后再退回旧版。保留租约、属性删除顺序、跨范围时刻与各范围可靠序号，不能复用旧代或清空顺序后继续采集。临时订阅、国标和旧告警各自独立。
5. 平台与 SDK 按兼容组合回退，原平台对应 SIP 1.8.10、ONVIF 0.1.2。旧 SQLite 初始化器会拒绝未知迁移历史。停写并留存当前库，核定备份点之后的业务增量和补偿方式，再将已演练的一致性备份恢复到独立位置，核对资产、用户、菜单关联、主键、历史与完整性，验证旧版重启后再切换。禁止直接删表、删除迁移记录或由全量种子覆盖非空库。MySQL 另查隐式提交残留，PostgreSQL 另核事务与升级顺序。未经实际方言演练不得据此宣称可回退。
