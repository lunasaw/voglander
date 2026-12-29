# Voglander 系统级监控与故障处理闭环设计

日期：2026-12-28
状态：设计方案已写入，接口契约待 Apifox 冻结
适用仓库：`voglander`、`vue-vben-admin/apps/web-antd`
对应契约草案：[`docs/contracts/monitoring-fault-closure/v1/README.md`](../../contracts/monitoring-fault-closure/v1/README.md)

领域术语：[`GLOSSARY.md`](../../../GLOSSARY.md)

## 0. 方案结论

本方案把现有“分析页”升级为系统级监控与故障处理入口，保留运行时入口 `/analytics`、路由名 `Analytics` 和已有权限体系。页面展示名称可以调整为“系统监控”，菜单和路由标识暂不更换，避免破坏动态菜单、权限快照和现有页面回放。

系统采用一个只读聚合接口驱动总览，故障详情、复盘搜索、待复盘事件、修复执行和恢复验证采用独立接口。现有设备、事件、告警、媒体节点、ZLM、任务和启动探针接口保持兼容，新增能力通过聚合层和故障领域层关联这些数据。

历史复盘属于参考证据。匹配结果必须返回命中的依据和适用性风险，不能把历史方案直接描述为当前环境事实。

接口状态为 `proposed_not_frozen`。本文不替代 Apifox 定义、Mock、共享快照或跨仓 SHA-256 锁。进入实现前，必须在 Apifox 评审、补齐正式响应和错误场景，并由前后端安装同一份共享快照。

## 1. 当前能力基线

### 1.1 分析页

- 静态路由模块为 `vue-vben-admin/apps/web-antd/src/router/routes/modules/dashboard.ts`。
- 页面组件为 `apps/web-antd/src/views/dashboard/analytics/index.vue`。
- 页面实际复用 `apps/web-antd/src/views/system/startup-samples/index.vue`。
- 动态菜单种子路径为 `/analytics`，组件为 `/dashboard/analytics/index`。
- 页面回放 Page-ID 为 `Analytics`，测试目录为 `apps/web-antd/tests/e2e/pages/public/Analytics/`。
- 旧 ECharts 文件使用演示数据，当前没有被分析页使用，也不能作为生产数据来源。

### 1.2 可复用的后端能力

| 能力 | 现有接口或数据 | 本方案用法 |
| --- | --- | --- |
| 启动探针 | `GET /business-settings/startup-analysis` | 基础服务健康和数据源状态 |
| 设备、通道 | `/api/v1/device/getPage`、`/api/v1/deviceChannel/getPage` | 在线率、受影响资源、详情钻取 |
| 设备事件 | `/api/v1/events/page`、`/api/v1/events/{eventId}`、`/api/v1/stream/events` | 事件时间线和实时更新提示 |
| 告警 | `/api/v1/alarm/getPage`、`/api/v1/alarm/get/{id}`、`/api/v1/alarm/ack` | 告警数量、严重级别、确认状态 |
| 媒体节点 | `/api/v1/mediaNode/*` | 节点数量、在线状态、心跳 |
| ZLM | `/zlm/api/statistic`、`/zlm/api/threads/load`、`/zlm/api/media/list`、`/zlm/api/session/list` | 当前会话、媒体统计、线程负载 |
| 任务审计 | `/api/v1/business-tasks/*`、`/api/v1/business-task-executions/*` | 修复执行的异步任务和审计时间线 |

### 1.3 已知缺口

当前不存在统一的系统级监控聚合接口，也不存在独立的故障事件、历史复盘、修复方案、修复执行和验证对象。缺失内容包括：

- SIP 注册成功率、处理量、超时、耗时和趋势。
- 设备、通道、节点的历史趋势聚合。
- 指标阈值和触发证据。
- 告警与事件、指标、资源的统一关联。
- 故障生命周期和影响范围。
- 复盘索引与匹配依据。
- 处理过程和验证结果。
- 受控日志引用接口。
- 数据延迟、数据来源和数据完整性状态。

## 2. 目标和边界

### 2.1 目标

页面和后端共同支持以下闭环：

```text
监控发现问题
→ 查看异常上下文
→ 关联历史复盘
→ 获取可执行的修复方案
→ 人工确认后执行或指导修复
→ 验证是否恢复
→ 记录本次处理结果
```

### 2.2 第一版范围

第一版覆盖：

- 数据库、Redis、ZLM 和地图启动探针。
- GB28181/SIP 配置和注册相关状态。
- 设备和通道在线状态。
- ZLM 节点健康、媒体会话和当前媒体统计。
- 设备事件和平台告警。
- 故障详情、历史复盘匹配、待复盘事件。
- 修复建议、人工确认、执行记录和恢复验证。
- 桌面端 1440×900 和窄屏 390×844。

### 2.3 非目标

本轮不包含：

- 修改既有设备、告警、媒体、SIP、ZLM 路由的外部语义。
- 自动执行高风险重启、切换和配置修改。
- 直接暴露原始日志、SIP 口令、凭据或内部授权判断。
- 把历史复盘作为当前故障事实。
- 手工修改 Apifox 生成的本地契约或 Mock。
- 视觉系统的大范围改版。

## 3. 用户任务和操作结果

### 3.1 日常值守

用户进入 `/analytics` 后，首先判断系统是否健康、数据是否新鲜，以及是否存在需要处理的严重异常。状态摘要必须同时展示当前值、观测时间和数据完整性。

完成标准是用户可以在一次页面访问中回答：

- 现在是否存在系统级异常。
- 哪些设备、通道、节点或服务受到影响。
- 影响是否仍在持续。
- 当前数据是否完整可信。
- 从哪里进入故障详情。

### 3.2 偶发排障

用户从异常列表或趋势异常点进入故障详情。详情页保留进入前的时间范围、资源筛选和当前选中项，展示触发指标、阈值、事件、告警和状态变化。

完成标准是用户可以确认：

- 这是当前环境事实还是历史参考。
- 历史复盘命中了哪些字段。
- 复盘适用性有哪些风险。
- 下一步是查看、建议、执行还是验证。

### 3.3 修复和验证

修复建议与执行动作分开。高风险动作必须先校验权限、目标、版本和幂等键，再要求用户确认。执行受理、执行完成和恢复验证分别显示。

失败时保留故障上下文、执行记录和有效输入，允许重新选择方案或创建待复盘事件。

## 4. 系统级信息架构

### 第一层，系统总览

- 系统整体健康状态。
- 当前异常数量。
- 严重告警数量。
- 受影响设备、通道、服务和节点数量。
- 最近一次数据更新时间。
- 数据是否延迟、不完整或不可用。

### 第二层，核心运行状态

- 设备在线和离线状态。
- 通道运行状态。
- SIP/GB28181 注册状态。
- 当前媒体会话和活跃流。
- ZLM 节点状态。
- 服务心跳。
- 可读取的关键资源使用情况。

### 第三层，趋势与异常

- 设备和通道在线率趋势。
- 媒体会话趋势。
- 告警趋势。
- 异常类型分布。
- 节点和服务状态变化。
- 指标异常时间线。

### 第四层，故障处理入口

故障详情抽屉或独立详情路由展示：

- 标题、严重级别、发生时间和持续时间。
- 影响范围和关联资源。
- 触发指标、实际值、阈值和采样时间。
- 关联告警、设备事件、节点状态变化和日志引用。
- 当前处理状态和最近处理记录。
- 匹配到的历史复盘及适用性风险。

### 第五层，监控复盘索引

复盘索引按以下字段检索：

- 问题现象。
- 告警类型。
- 指标名称。
- 服务或模块。
- 设备、通道或节点类型。
- 根因。
- 修复方案。
- 适用版本。
- 适用环境。
- 修复结果。
- 验证方式。
- 复盘时间。

无匹配时显示“暂无匹配复盘”，并允许创建待复盘事件。

## 5. 领域对象

```text
MonitoringMetric
    └── MetricSnapshot
            └── Alert
                    └── FaultEvent
                            ├── HistoricalReview
                            ├── RemediationPlan
                            ├── RemediationExecution
                            └── VerificationResult
```

### 5.1 MonitoringMetric

指标定义包含：

- `metricKey`
- `displayName`
- `unit`
- `source`
- `aggregation`
- `freshnessSlaMs`
- `thresholdPolicy`
- `scopeType`
- `enabled`

### 5.2 MetricSnapshot

指标快照包含：

- 指标键和值。
- 时间窗口和观测时间。
- 数据来源。
- 延迟和完整性。
- 阈值和比较结果。
- 设备、通道、节点或服务维度。

缺少数据时返回 `UNKNOWN`，来源部分失败时返回 `PARTIAL`，不把缺失值编码成零。

### 5.3 Alert

现有 `tb_alarm` 作为历史兼容基础。新增聚合层需要补充或计算：

- 标准化严重级别。
- 告警生命周期。
- 恢复时间。
- 触发指标和阈值。
- 影响资源。
- 关联设备事件和故障事件。
- 处理状态。

告警确认与故障恢复分开表达。

### 5.4 FaultEvent

故障事件是当前环境中的事实，包含：

- 标题和严重级别。
- 发生时间和持续时间。
- 影响资源。
- 关联告警和事件。
- 指标快照。
- 触发阈值。
- 数据源状态。
- 日志引用和 traceId。
- 当前处理状态。
- 版本号和审计信息。

状态定义：

```text
DETECTED
REPLAY_LINKED
GUIDANCE_READY
EXECUTING
VERIFIED_RECOVERED
FAILED
NO_MATCH
```

`NO_MATCH` 表示当前没有可用历史复盘，故障事件仍保留处理上下文。

### 5.5 HistoricalReview

历史复盘是参考资料，包含：

- 问题摘要。
- 影响范围。
- 根因分析。
- 修复步骤。
- 是否需要重启、切换或修改配置。
- 风险和回滚方式。
- 适用版本和环境。
- 修复后的验证项。
- 最终处理结果。
- 检索索引字段。

匹配结果必须保存 `matchReasons`、`matchScore`、`applicabilityRisk` 和 `inconsistentFields`。

### 5.6 RemediationPlan

修复方案包含：

- 方案步骤。
- 适用条件。
- 目标资源。
- 所需权限。
- 是否需要人工确认。
- 是否需要重启、切换或配置变更。
- 风险。
- 回滚步骤。
- 幂等要求。
- 验证项。

### 5.7 RemediationExecution

修复执行记录包含：

- 方案 ID。
- 故障事件 ID。
- 执行人。
- 目标资源。
- 权限校验结果。
- 用户确认记录。
- 关联任务 ID 和执行 ID。
- 开始、结束和当前状态。
- 操作事件和结果。
- 失败原因和重试记录。

长耗时操作复用 `BusinessTask` 和 `BusinessTaskExecution`，新增故障事件关联和修复任务类型。

### 5.8 VerificationResult

验证结果包含：

- 验证项。
- 期望值和实际值。
- 观测时间。
- 数据来源。
- 证据引用。
- 验证人。
- `VERIFIED_RECOVERED`、`NOT_RECOVERED` 或 `UNKNOWN`。

只有验证成功才允许将故障事件状态改为 `VERIFIED_RECOVERED`。

## 6. 后端技术方案

### 6.1 读取聚合层

新增 `MonitoringDashboardQueryService`，由 Controller 调用领域服务，再由领域服务调用各领域读取器。Controller 不直接访问 Mapper、JDBC 或持久化 Service。

读取器职责建议如下：

| 读取器 | 数据源 |
| --- | --- |
| `StartupProbeReader` | 启动探针和基础服务状态 |
| `DeviceHealthReader` | 设备状态和注册、心跳时间 |
| `ChannelHealthReader` | 通道状态 |
| `SipHealthReader` | SIP 注册和事务指标 |
| `AlarmReader` | `tb_alarm` 和告警查询 |
| `DeviceEventReader` | 设备事件和事件时间线 |
| `MediaNodeReader` | 媒体节点和心跳 |
| `ZlmMetricReader` | ZLM 统计、媒体和线程负载 |
| `TaskAuditReader` | 任务执行和审计记录 |

每个数据源设置独立超时。单个来源失败时，聚合响应保留其他来源，并在 `freshness.sources` 返回来源状态。

### 6.2 快照和趋势

实时总览从已有服务读取并按短 TTL 缓存。趋势数据使用定时采样写入指标快照表，避免从设备、事件和 ZLM 明细表实时重算长时间范围。

建议采样策略：

- 总览采样间隔 15 秒。
- 趋势采样间隔 30 秒。
- 默认趋势窗口 24 小时。
- 单个来源的实际采样时间由响应返回。
- 采样失败不写入虚假零值，保留失败状态。

### 6.3 建议新增存储对象

第一版建议新增以下表或等价存储对象：

- `tb_monitor_metric_definition`
- `tb_monitor_metric_snapshot`
- `tb_fault_event`
- `tb_fault_evidence`
- `tb_fault_event_timeline`
- `tb_fault_review`
- `tb_remediation_plan`
- `tb_remediation_execution`
- `tb_fault_verification`

建议索引：

- 指标键、时间和范围。
- 故障状态、严重级别和发生时间。
- 设备、通道、节点和服务关联。
- 复盘的告警类型、指标、模块、版本、环境和结果。
- 执行记录的故障事件、状态和开始时间。

历史复盘正文可以保留结构化 JSON，但用于检索的字段必须单独落列或建立可验证索引，不能只把所有条件塞进不可查询的 JSON。

### 6.4 日志和敏感数据

故障上下文只保存受控引用：

- `traceId`
- 日志实例 ID
- 时间范围
- 组件和级别
- 脱敏摘要
- 访问权限

禁止保存 SIP 口令、Authorization、Cookie、JWT、文件正文和内部授权判断。

## 7. 状态和一致性规则

### 7.1 故障状态

```text
DETECTED → REPLAY_LINKED → GUIDANCE_READY → EXECUTING
EXECUTING → VERIFIED_RECOVERED
EXECUTING → FAILED
DETECTED → NO_MATCH
NO_MATCH → GUIDANCE_READY
FAILED → GUIDANCE_READY
FAILED → EXECUTING
```

状态变化必须：

- 记录操作人或系统来源。
- 记录发生时间。
- 记录前后状态。
- 记录原因和证据引用。
- 使用乐观版本号防止旧请求覆盖当前事件。

### 7.2 告警和故障的关系

- 告警确认不会自动把故障标记为恢复。
- 故障恢复验证不会自动确认所有关联告警。
- 一个故障可以关联多个告警和设备事件。
- 一个告警只能在授权范围内关联当前故障。

### 7.3 历史复盘的适用性

复盘匹配必须至少比较：

- 现象。
- 告警类型。
- 指标名称。
- 服务或模块。
- 资源类型。
- 版本。
- 环境。

版本、环境、数据来源或现象不一致时必须显示风险，并禁止使用“已验证适用”等事实性文案。

## 8. API 契约概览

规范性契约位于 [`docs/contracts/monitoring-fault-closure/v1/README.md`](../../contracts/monitoring-fault-closure/v1/README.md)。拟新增接口如下：

| 方法 | 路径 | 目的 |
| --- | --- | --- |
| GET | `/api/v1/monitoring/dashboard` | 系统级聚合总览 |
| GET | `/api/v1/monitoring/fault-events/{faultEventId}` | 故障详情和上下文 |
| GET | `/api/v1/monitoring/fault-reviews` | 历史复盘检索 |
| POST | `/api/v1/monitoring/fault-events` | 创建待复盘事件 |
| POST | `/api/v1/monitoring/fault-events/{faultEventId}/remediation-executions` | 记录并启动修复执行 |
| GET | `/api/v1/monitoring/fault-events/{faultEventId}/remediation-executions/{executionId}` | 获取执行状态和审计时间线 |
| POST | `/api/v1/monitoring/fault-events/{faultEventId}/verifications` | 提交恢复验证 |

现有设备、事件、告警、媒体节点、ZLM 和任务接口保持原有方法、路径、参数、响应和错误语义。

## 9. 权限设计

建议新增权限：

- `Monitoring:View`
- `Monitoring:Sensitive:View`
- `Monitoring:Fault:View`
- `Monitoring:Fault:Create`
- `Monitoring:Remediation:Execute`
- `Monitoring:Verification:Submit`
- `Monitoring:Review:Manage`

权限必须在后端校验。前端隐藏按钮只能改善体验，不能作为安全边界。

## 10. 前端实现边界

前端只消费契约字段，不根据设备名称、状态文本或历史复盘内容自行推断故障事实。

建议新增：

- `src/api/monitoring.ts`
- `src/types/monitoring.ts`
- `src/views/dashboard/analytics/composables/useMonitoringDashboard.ts`
- `src/views/dashboard/analytics/modules/HealthSummary.vue`
- `src/views/dashboard/analytics/modules/RuntimeOverview.vue`
- `src/views/dashboard/analytics/modules/TrendPanels.vue`
- `src/views/dashboard/analytics/modules/AlertFeed.vue`
- `src/views/dashboard/analytics/modules/FaultDetailDrawer.vue`
- `src/views/dashboard/analytics/modules/ReviewMatchList.vue`
- `src/views/dashboard/analytics/modules/RemediationPanel.vue`
- `src/views/dashboard/analytics/modules/VerificationPanel.vue`

组件只处理展示和交互。故障状态转换、权限判定、幂等键和审计事实由后端负责。

## 11. 失败恢复和请求并发

- 每次刷新拥有请求代次，旧响应不能覆盖当前选中的故障。
- 故障详情使用稳定的 `faultEventId` 作为选中对象。
- 切换筛选后，旧趋势请求不得覆盖新的时间范围。
- SSE 只触发刷新提示，不能直接覆盖权威快照。
- 详情请求失败时保留上一条故障选择和筛选条件，并显示重试入口。
- 修复执行失败时保留原始证据和执行上下文。
- 版本冲突返回 409，前端必须重新读取详情后再决定是否重试。

## 12. 验收计划

### 12.1 前端选测

- `pnpm test:offline`
- `pnpm test:pages:check --base origin/dev`
- `pnpm test:pages Analytics`
- `pnpm --filter @vben/web-antd typecheck`
- `pnpm --filter @vben/web-antd build`
- 受影响组件的单元和组件回归

### 12.2 页面回放

覆盖桌面 1440×900 和窄屏 390×844：

- 系统健康状态和数据延迟。
- 告警和故障进入详情。
- 故障上下文完整展示。
- 历史复盘匹配依据和适用性风险。
- 无匹配时创建待复盘事件。
- 建议、执行、验证状态区分。
- 时间范围、异常筛选和刷新。
- 请求路径、参数、调用次数和失败恢复。
- 权限不足阻止高风险操作。
- 无横向溢出和不可操作区域。

### 12.3 后端契约测试

由后端按接口范围补充 MockMvc 选测：

- 成功响应。
- 空数据。
- 部分来源失败。
- 数据延迟和未知状态。
- 未登录和无权限。
- 非法时间范围。
- 资源无权限。
- 版本冲突。
- 幂等冲突。
- 修复执行失败。
- 验证失败和重复验证。

真实设备、真实媒体节点、真实 SIP 和跨系统联调需要另外授权，不能由本设计文档视为已完成。

## 13. 交付顺序

1. 确认业务规则和接口路径。
2. 在 Apifox 创建并评审接口、模型、权限和正式场景。
3. 导出并冻结共享契约，前后端安装同版快照。
4. 后端实现聚合读取和故障领域模型。
5. 后端补充 MockMvc 契约测试和迁移脚本。
6. 前端实现总览、详情、复盘、修复和验证交互。
7. 前端完成离线页面场景和组件回归。
8. 前后端分别独立 QA。
9. 按跨仓交接模板记录提交 SHA、契约 SHA-256、测试范围、未覆盖项和回退版本。

## 14. 当前工作区风险

检查时发现：

- `vue-vben-admin` 当前检出 `main`，规范要求日常开发基于 `dev`。
- `voglander` 当前检出 `master`，且有未跟踪的 `.apifox/` 和 `.worktrees/`。
- 本方案没有修改这些工作区状态。

实现前必须选定目标分支，并保留未跟踪目录的归属和清理决定。

## 15. 设计状态

本文已写入技术方案和契约边界。Apifox 接口、正式 Mock、共享快照、数据库迁移、业务代码和测试仍未开始。任何实现 PR 都必须引用本文和契约版本，不得以本文中的示例 JSON 代替 Apifox 正式契约。
