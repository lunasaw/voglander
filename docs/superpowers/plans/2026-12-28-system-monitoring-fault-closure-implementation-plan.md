# 系统监控指标实施计划

日期：2026-12-28

状态：契约已冻结，后端采样和前端展示已实现

工作区：`.worktrees/system-monitoring-fault-closure`

后端分支：`feat/system-monitoring-fault-closure`，基于 `origin/dev`

前端分支：`feat/system-monitoring-fault-closure`，基于 `github/dev`

本计划已按用户最新范围收敛。第一版只做指标采集、快照保存、聚合读取、趋势展示和数据新鲜度提示。故障事件、历史复盘、修复方案、修复执行和恢复验证暂不实施。

## 1. 交付结果

第一版交付以下能力。

- 保留 `/analytics`、路由名 `Analytics` 和现有 Page-ID。
- 通过只读聚合接口展示设备、通道、媒体会话、ZLM 节点、告警和设备事件指标。
- 通过后台采样器追加保存指标快照。
- 通过时间范围查询读取趋势序列。
- 返回每个指标的单位、观测时间、来源、延迟、数据状态和原因。
- 对来源部分失败、过期、未知和不可用进行明确展示。
- 在桌面 1440×900 和窄屏 390×844 下保持可用。
- 保留旧启动分析接口和页面回退行为。

本轮不包含故障事件、复盘、修复执行、恢复验证、自动阈值告警和高风险运维动作。

## 2. 已确认决定与待冻结决定

已确认的范围决定如下。

- 第一版只记录和展示指标。
- 浏览器不提供指标快照写入接口。
- 页面刷新只读取快照，不在 HTTP 请求中触发外部采样。
- 继续使用 `/analytics`、`Analytics` 和现有启动分析回退。
- 缺失值使用 `null` 和原因，不使用零值代替。
- 数据状态使用 `FRESH`、`PARTIAL`、`STALE`、`UNKNOWN` 和 `UNAVAILABLE`。
- 第一版不定义故障状态、复盘状态、执行状态和验证结果。

进入实现前必须在 Apifox 固定以下内容。

- 两个新增读取接口的正式路径、字段、分页和错误体。
- 首版指标目录、单位、值类型、来源和采样周期。
- `alarmLevel` 到严重告警计数的映射。
- 数据库、Redis 和 ZLM 来源的超时和不可用规则。
- 本版采用单实例进程内互斥，多实例调度锁延后。
- 快照保留 7 天，每小时清理，聚合缓存 15 秒、快照缓存 30 秒，趋势最大 7 天。
- `Monitoring:View` 作为全局权限，接口同时接受用户直接权限和活动角色权限。
- SIP 指标是否延后到后续版本。当前按延后处理。

## 3. 工作区和协作边界

| 目录 | 角色 | 分支基线 | 交付内容 |
| --- | --- | --- | --- |
| `.worktrees/system-monitoring-fault-closure/voglander` | 后端提供方 | `origin/dev` | 指标定义、快照、采样器、读取器、聚合接口和 MockMvc 测试 |
| `.worktrees/system-monitoring-fault-closure/vue-vben-admin` | 前端消费方 | `github/dev` | Analytics 指标页、类型、API 封装、趋势和页面回放 |
| 根目录 `system-monitoring-fault-closure.code-workspace` | 多根工作区入口 | 无 | 本次两个受影响仓库 |

`sip-proxy` 和 `zlm-spring-boot-starter` 本轮只作为现有能力提供方读取，不修改代码或版本。若实施中发现必须改变 SDK 或媒体协议，另开专项。

## 4. 依赖关系和阶段门禁

```text
指标目录和来源核对
    ↓
Apifox 接口、模型、权限、错误和场景评审
    ↓
双仓生成同版快照与锁，核对原始 SHA-256
    ↓
后端表结构、采样器和读取器 ─┐
                              ├─ 后端 MockMvc 选测
前端类型与请求生命周期 ────────┘
    ↓
前端摘要、趋势和来源状态
    ↓
后端自验与前端自验
    ↓
独立 QA 使用同一完整 SHA 和同一契约输入
```

| 阶段 | 完成条件 | 未满足时的处理 |
| --- | --- | --- |
| 指标核对 | 每个指标都有来源、单位、采样周期、空值和失败规则 | 只补调研，不写实现 |
| 契约冻结 | Apifox 两个接口和场景已发布，双仓锁与 SHA-256 一致 | 保留草案，不新增接口调用 |
| 后端基础 | 表结构、采样批次、清理策略和来源失败规则通过单测 | 不进入 Controller 实现 |
| 后端接口 | 总览、快照、空数据、过期、部分失败和权限场景通过 MockMvc | 不交接给前端 |
| 前端页面 | Analytics 指标场景在桌面和窄屏通过，旧请求不能覆盖新筛选 | 修复后重新跑目标页 |
| 独立 QA | 干净候选、同一 SHA、同版契约输入，实跑与计数完整 | 标记待验，不合并 |

## 5. 后端实施计划

### B0 现状核对和契约冻结

目标是把指标草案转换为可执行输入，不改变既有接口。

任务如下。

1. 核对设备、通道、告警、设备事件、媒体会话、媒体节点、ZLM 和启动探针的实际读取类。
2. 为每个首版指标记录来源、查询条件、单位、观测时间、超时、空值和失败状态。
3. 固定以下指标键。
   - `device.online_rate`
   - `device.online_count`
   - `channel.online_rate`
   - `media.session_count`
   - `zlm.node_health_rate`
   - `alarm.open_count`
   - `alarm.critical_count`
   - `event.recent_count`
4. 在 Apifox 创建并评审以下接口。
   - `GET /api/v1/monitoring/dashboard`
   - `GET /api/v1/monitoring/metrics/{metricKey}/snapshots`
5. 补齐成功、空数据、部分来源失败、数据过期、未知、未登录、无权限、参数错误、指标不存在和聚合不可用场景。
6. 导出脱敏快照，在前端运行 `pnpm apifox:freeze` 和 `pnpm apifox:import`，把同版快照和锁安装到后端。
7. 记录 `exportSha256`、`contract.json` 的 SHA-256 和场景 ID。

验证如下。

```bash
python3 -B scripts/backend-regression/shared_contract.py
```

前端和后端锁文件的原始字节 SHA-256 必须相同。

### B1 指标定义、快照和数据库

建议保持现有分层，Controller 只调用聚合服务或快照查询服务，持久化集中在 repository 层。

后端文件边界如下。

- `voglander-common/src/main/java/io/github/lunasaw/voglander/common/enums/monitoring/`
  - 数据状态、指标值类型和指标范围枚举。
- `voglander-repository/src/main/java/io/github/lunasaw/voglander/repository/entity/`
  - `MonitoringMetricDefinitionDO`
  - `MonitoringMetricSnapshotDO`
- `voglander-repository/src/main/java/io/github/lunasaw/voglander/repository/mapper/`
  - 定义查询、最近快照、范围查询和批次写入方法。
- `voglander-manager/src/main/java/io/github/lunasaw/voglander/manager/domaon/dto/`
  - 指标定义、快照、来源状态和聚合结果 DTO。
- `voglander-service/src/main/java/io/github/lunasaw/voglander/service/monitoring/`
  - 采样器、读取器、聚合和缓存编排。
- `voglander-web/src/main/java/io/github/lunasaw/voglander/web/api/monitoring/`
  - Controller、请求参数、响应 VO 和装配器。

数据库对象如下。

| 对象 | 作用 | 必要索引 |
| --- | --- | --- |
| `tb_monitor_metric_definition` | 指标键、名称、类型、单位、来源、采样周期和新鲜度 SLA | `metric_key` 唯一 |
| `tb_monitor_metric_snapshot` | 指标值、观测时间、写入时间、状态、来源和维度 | `metric_key + observed_at`，范围和来源 |

实施要求如下。

1. 为 SQLite、MySQL 和项目支持的其他方言分别增加迁移或初始化脚本，更新测试 `schema-sqlite.sql`。
2. 使用稳定的数值精度和单位编码，缺失值允许为 `NULL`。
3. 维度字段优先使用结构化列，确有扩展需要时才使用受控 JSON。
4. 使用批次标识和唯一约束避免同一实例重复写入同一批次。
5. 明确采样失败、部分批次失败和事务回滚行为。
6. 明确保留期、清理周期和批量清理上限。
7. 持久化时间使用 UTC，VO 返回 Unix 毫秒。
8. 补充表结构、索引、唯一约束和清理策略单测。

### B2 启动探针抽取和读取器

当前 `StartupAnalysis` 同时负责调度、数据库和 Redis 探测、媒体节点健康判断以及旧接口响应。先抽取可复用的探针服务和只读快照模型。

任务如下。

1. 保留 `StartupAnalysisController` 的路由、权限和旧 JSON 结构。
2. 让旧接口适配器转换旧状态和时间格式，不改变旧页面契约。
3. 让 `StartupProbeReader` 和旧接口共同读取探针快照。
4. 为设备、通道、媒体会话、ZLM、告警和事件建立小型读取器。
5. 每个读取器返回值、状态、观测时间、延迟和原因。
6. 没有稳定来源的 SIP 指标不加入首版读取器。
7. 每个来源设置独立超时和异常映射，单个来源失败时继续返回其他来源。

读取器输出不得把不可用指标写成 0。`UNKNOWN` 和 `UNAVAILABLE` 必须带原因。

### B3 统一采样器和缓存

任务如下。

1. 只创建一个批次采样入口，不为每个指标单独创建定时任务。
2. 采样批次调用已启用读取器，按定义追加快照。
3. 采样失败记录来源状态和原因，不写入假零值。
4. 为批次写入设置事务边界，失败时回滚整批或按冻结规则保留可识别的部分状态。
5. 本版使用单实例进程内互斥完成可靠采样。多实例部署时需补充分布式调度锁，或明确单实例部署约束。
6. 设计清理任务，按观测时间批量删除过期快照，避免长事务。
7. 聚合结果使用短 TTL 缓存，缓存键包含授权范围、时间范围、资源筛选和指标集合。
8. 新快照写入后失效受影响指标范围的缓存。
9. 记录采样批次成功数、失败数、耗时和最后成功时间，供测试与运行排障使用。

### B4 聚合和快照接口

任务如下。

1. `GET /monitoring/dashboard` 校验时间范围、范围上限、指标键和资源筛选。
2. 默认读取最近快照和 24 小时趋势。
3. `GET /monitoring/metrics/{metricKey}/snapshots` 按时间升序返回分页快照。
4. 聚合响应统一生成 `schemaVersion`、`observedAt`、`freshness` 和 `sources`。
5. 读取接口不得触发外部探测和快照写入。
6. 当前用户无权访问筛选资源时，在聚合前拒绝请求。
7. 资源不存在和无权限的错误体按既有错误规范返回，不泄漏资源存在性。
8. 来源部分失败时返回 HTTP 200 和 `PARTIAL`，全部不可用时返回 503。
9. 业务码、错误体、分页字段、时间范围上限和空值规则与 Apifox 保持一致。

### B5 后端契约测试和门禁

测试放在 `voglander-web/src/test/java/io/github/lunasaw/voglander/`，按接口、采样器和领域拆分。

最低选测范围如下。

- `MonitoringMetricSchemaTest`
  - SQLite 初始化、索引、唯一约束和字段类型。
- `MonitoringSamplerTest`
  - 正常批次、部分来源失败、重复批次、异常回滚和清理策略。
- `MonitoringDashboardControllerTest`
  - 默认时间范围、指标集合、完整来源、部分失败、过期、未知和不可用。
  - 非法时间范围、指标键、未登录、无权限和资源范围。
- `MonitoringSnapshotControllerTest`
  - 时间升序、分页、空数组、指标不存在和范围上限。
- `StartupProbeCompatibilityTest`
  - 旧启动分析响应和权限语义不变。

每个测试都通过 MockMvc 或进程内入口调用候选逻辑，替代外部数据库、缓存、ZLM、设备和任务执行器。不能用预制响应代替被测逻辑。

## 6. 前端实施计划

### F0 契约安装和页面基线

1. 在前端分支安装后端同版 Apifox 快照和锁，核对原始字节 SHA-256。
2. 保留现有 `Analytics` Page-ID 和启动分析回退场景。
3. 记录当前 `index.vue`、启动探针组件、路由模块和页面场景基线。
4. 只在正式契约冻结后新增 `requestClient` 调用和离线响应场景。

### F1 类型、API 和请求生命周期

建议文件如下。

- `apps/web-antd/src/api/monitoring.ts`
- `apps/web-antd/src/types/monitoring.ts`
- `apps/web-antd/src/views/dashboard/analytics/composables/useMonitoringDashboard.ts`
- `apps/web-antd/src/views/dashboard/analytics/composables/useMonitoringRefresh.ts`

任务如下。

1. 类型完整表达指标值类型、数据状态、空值、来源、延迟、分页和错误体。
2. API 封装只描述两个正式接口，不在前端推断指标状态。
3. 统一时间范围、资源筛选、自动刷新、手动刷新和最近成功时间。
4. 用请求代次或取消机制阻止旧总览和趋势响应覆盖新筛选。
5. 组件卸载、路由离开和页面隐藏时清理定时器与请求。
6. 读取失败时保留最近成功数据和当前筛选，显示重试入口。

### F2 摘要、趋势和来源状态

建议组件如下。

- `MonitoringToolbar.vue`
- `MetricSummaryGrid.vue`
- `MetricTrendPanel.vue`
- `MonitoringSourceStatus.vue`
- `MonitoringEmptyState.vue`

任务如下。

1. 顶部显示时间范围、资源筛选、指标选择、手动刷新、自动刷新、最近观测时间和完整性。
2. 摘要数值全部来自聚合接口，空值显示未知和原因。
3. 趋势显示当前值、单位、观测时间、数据状态和缺口。
4. 部分失败和过期时保留旧值，同时显示旧值时间和来源状态。
5. 来源状态展示数据库、Redis、ZLM、设备、通道、告警和事件的脱敏状态。
6. 页面不把 200 响应当作所有来源成功。

### F3 页面回归和组件验证

在 `apps/web-antd/tests/e2e/pages/public/Analytics/` 增加以下场景。

| 场景 | 关键断言 |
| --- | --- |
| `metrics-healthy` | 摘要、单位、观测时间和来源状态来自接口 |
| `metrics-partial` | 部分来源失败，其他指标仍可见 |
| `metrics-stale` | 旧值、观测时间和过期状态可见 |
| `metrics-trend` | 趋势按时间升序显示，空点不补零 |
| `metrics-empty` | 无快照时空状态和重试入口可见 |
| `metrics-refresh-race` | 旧响应不能覆盖新筛选 |
| `metrics-permission` | 403 显示无权限，不显示伪造空数据 |
| `metrics-narrow` | 390×844 无横向溢出 |
| `startup-fallback` | 旧启动分析入口仍然可回退 |

目标页日常选测如下。

```bash
pnpm test:offline
pnpm test:pages:check --base origin/dev
pnpm test:pages Analytics
pnpm --filter @vben/web-antd typecheck
pnpm --filter @vben/web-antd build
```

按实际改动补 `pnpm test:components:unit` 和 `pnpm test:components:changed`。不自动追加无关页面或全站回归。

## 7. 并行开发分工

契约冻结后可以并行。

- 后端 B1、B2、B3 和前端 F1 可以在各自工作树进行，前端只依赖已冻结类型和场景。
- 后端 B4、B5 与前端 F2、F3 通过契约场景交接。

必须串行。

1. Apifox 冻结先于任何新增接口调用和本地正式 Mock。
2. 表结构和采样批次规则先于采样器实现。
3. 后端接口契约测试和前端类型消费先于整页回放。
4. 开发自验先于独立 QA。
5. 独立 QA 使用完整候选 SHA，不能复用开发者脏工作树。

## 8. 验收矩阵

| 编号 | 场景 | 后端证据 | 前端证据 | 通过标准 |
| --- | --- | --- | --- | --- |
| M1 | 指标健康 | 采样器和 dashboard MockMvc | `metrics-healthy` | 当前值、单位、观测时间和来源一致 |
| M2 | 来源部分失败 | 聚合异常替身 | `metrics-partial` | HTTP 200、`PARTIAL`，缺失来源不伪装为零 |
| M3 | 数据过期 | 延迟和旧快照测试 | `metrics-stale` | 显示旧值时间、状态和手动刷新 |
| M4 | 趋势读取 | 快照排序和分页测试 | `metrics-trend` | 按时间升序返回，缺点保持空值 |
| M5 | 空数据 | 空快照测试 | `metrics-empty` | 空状态和原因清晰 |
| M6 | 权限和范围 | 401、403、资源越权 | `metrics-permission` | 后端拒绝越权，不泄漏资源存在性 |
| M7 | 并发刷新 | 请求代次测试 | `metrics-refresh-race` | 迟到响应不覆盖新筛选 |
| M8 | 窄屏 | 无需真实服务 | `metrics-narrow` | 390×844 可操作且无横向溢出 |
| M9 | 旧兼容 | 启动分析兼容测试 | `startup-fallback` | 旧接口、权限和页面回退不变 |

## 9. 交付和回退

每个仓库单独记录以下交接内容。

- 完整候选提交 SHA。
- Apifox 项目、分支、接口和场景 ID。
- `exportSha256`、前端 `contract.json` SHA-256 和锁版本。
- 实际运行命令、应跑数、实跑数、通过数、失败数、错误数、跳过数和未覆盖项。
- 桌面和窄屏结论。
- 后端 MockMvc 场景和外部依赖替身说明。
- 旧启动分析回退结果。

回退策略如下。

- 新接口只新增 `/api/v1/monitoring/*`，既有接口保持不变。
- `/analytics` 页面保留旧启动分析组件作为可切换回退内容。
- 数据迁移只新增指标定义和快照表，不修改既有告警、设备和媒体表语义。
- 采样器关闭后保留历史快照，按清理策略处理，不删除既有业务数据。

## 10. 当前验证状态

已完成。

- 新工作区和双仓特性分支创建。
- 四份设计材料复制到隔离工作区。
- 指标范围收敛为记录和展示。
- 指标设计、契约草案、前端方案和实施计划已同步更新。
- 未修改既有业务代码、路由、菜单、Apifox 正式快照或本地 JSON Mock。

尚未完成。

- Apifox 评审、正式 Mock、双仓契约锁和 SHA-256 核对。
- 数据库迁移、采样器、后端业务代码和前端业务代码。
- 后端 MockMvc、前端组件和 Analytics 页面回归。
- 独立 QA、真实环境验收、跨系统联调和部署。

在契约冻结前，以上未完成项是计划门禁，不是失败验收结果。

## 11. 重构影响评估

第一版的重构范围已经从故障闭环收窄为指标读取和快照子系统。

### 11.1 启动探针抽取属于中等重构

当前 `StartupAnalysis` 同时负责调度、数据库和 Redis 探针、媒体节点健康判断以及旧接口响应。复制一份探针代码会让旧启动页和指标页的健康判断逐渐分叉。

建议在 `voglander-service` 增加可复用探针服务和只读快照模型，保留旧 Controller 作为适配器。旧状态和时间格式由适配器转换，新指标读取器消费同一份探针快照。

### 11.2 趋势快照是新增子系统

快照表、采样调度、缓存和清理会增加数据库写入量、SQLite 锁竞争和多实例调度问题。首版只固定有限指标和 24 小时趋势，使用一个批次采样器和明确保留期。暂不建设通用指标平台。

### 11.3 资源权限保持现有边界

首版只增加 `Monitoring:View`，按当前用户已有的设备、通道和节点可见范围过滤。资源级监控 ACL、跨站点聚合和敏感指标权限延后单独设计。

### 11.4 前端改动属于局部页面重构

Analytics 页面拆分为工具栏、摘要卡、趋势、来源状态和空状态组件。无需引入全局状态库、重写路由系统或迁移整个 dashboard 目录。

### 11.5 推荐边界

| 项目 | 第一版处理 | 后续条件 |
| --- | --- | --- |
| 启动探针抽取 | 做，保留旧接口适配器 | 其他探针也要复用时再统一框架 |
| 指标读取器 | 做，按来源建立小型读取器 | 来源数量显著增加时再评估注册表 |
| 指标快照 | 做最小采样器、24 小时趋势和清理 | 需要长周期、多租户和自助指标时再平台化 |
| 资源级 ACL | 复用现有可见范围 | 普通用户需要复杂资源授权时单独立项 |
| 故障闭环 | 暂不做 | 有明确故障处理需求时重新评审 |
| 前端全局架构 | 不做 | 多页面共享监控状态时再评估全局 store |

## 9. 本次冻结输入

Apifox 项目 `6629203`、分支 `6336767` 已冻结接口 `552681958` 和 `552681968`。版本为 `vog-shared-23b43afa61dae548`，双仓 `contract.json` SHA-256 为 `24724605d76457e4283ae8ea9fdd264c8303cb3d0dfc2203a6e191a6de808f30`，原始导出 SHA-256 为 `05ff3fc5ccf4cdc6a398b79734d46a328bdb5fd8bc76537df03e88137435ebc7`。
