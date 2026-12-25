---
name: voglander-development
description: Voglander 后端开发与交验入口。用于功能、修复、重构、审查、工程文档、菜单、SIP 与日志排障、CI 结果核对和分支合并。按影响选择 Mock 数据的接口契约测试、工程门禁与独立 QA。
---

# 从一句需求到验收

先按[公共协作 Skill](../contract-collaboration/SKILL.md)识别提供方和消费方。新接口先按[共享契约流程](../../../docs/development/apifox-contract.md)评审并交接，冻结输入与生产实现分开提交。前端、后端分别合入同版快照后独立开发，运行 `python3 -B scripts/backend-regression/shared_contract.py` 核对本仓锁、路由与样例，随后用进程内用例核对实际行为。功能回放不做视觉验收。

跨仓变更在[交接单](references/operations.md)逐项列出实际依赖。国标、ONVIF 及媒体封装分别核对 Sip-Proxy、Onvif-Proxy 和 zlm-spring-boot-starter 的 Maven 坐标、版本及调用方向。与模拟器按设备行为和场景 ID 对应，独立验收用本仓隔离替身，不依赖模拟器启动。需要上游修复时把最小复现交给对应仓库，在本仓另测适配和失败回读。保持 API-01 的独立决策与兼容要求。

从仓库根目录看 AGENTS.md、git status --short -uall 和[规范索引](../../../docs/development/README.md)。区分已有修改和本单增量。按下表匹配意图及实际调用链，合并命中行，同阶段、同候选、同执行者和输入下去重，保留红绿复验与独立 QA。专项可直接进入，完成后交回当前任务，不递归路由。

纯文档直接走末行。仅排障、交接或独立验收时按下文的验收范围选专项，不加载无关架构资料。业务改动和审查先按[架构分析](references/impact.md)查源码。按[工作流](../../../docs/development/workflow.md)调研，功能开发给出 Check（范围、已核实的类#方法、外部行为、拟选门禁与场景、风险与待决项），等确认再设计、自审、从底向上红绿重构。沿用已确认决定。未指定的上限、权限、空值等先查同域约定，区分建议和既有事实，不凭空设默认值。小 Bug 先锁定原失败和影响。审查只按真实差异列位置、严重度、复现和测试缺口，不擅改。只读任务给出拟执行项，不能记作实跑。

## 新环境依赖与基线

配合 `$voglander-workflow` 的公共预检，在本仓全新环境中按需补齐以下本仓专属依赖：

- **构建与校验**：JDK 17+、Maven 3.9+、Python 3（`scripts/backend-regression/shared_contract.py` 与 `scripts/governance/gate.py` 仅使用标准库，无需额外第三方 pip 包）。
- **Apifox 契约**：涉及平台 HTTP 接口或 JSON Mock 评审与导出时，按 `$voglander-workflow` 补齐 `apifox-cli@2.2.12` 与鉴权（项目 `6629203`）。
- **离线基线命令**：`python3 -B scripts/backend-regression/shared_contract.py`（核对共享契约锁、路由与样例）、`python3 -B scripts/governance/gate.py docs`（纯文档与链接门禁）；代码改动按影响执行对应工程门禁与进程内 MockMvc 单测，默认不启动真实数据库、Redis、ZLM 或设备模拟器。

## 场景、规则与选测

**日常只做 Mock 数据的接口契约测试。** 从开发、自验、独立 QA、返修到合入，按[工作流 §5](../../../docs/development/workflow.md#后端独立验收)选受影响的接口。用同版 Apifox 脱敏样例和 MockMvc 等进程内入口调用候选。保留绑定、校验、适用的鉴权链、被测业务、异常映射和序列化。Mock 数据、存储、缓存、时钟、设备、媒体与外部服务。缺场景先补契约，禁止用预制响应代替执行。新发现且不影响交付和数据安全的问题只登记。

“全部修复”“验收”和合入不触发真实环境或全量。全量须用户明确要求，全量契约测试仍用 Mock。仅用户明确要求真实验收时，才在指定范围内加载环境手册。保留 GitHub 必需检查，分别记录契约、CI、独立 QA 和真实验收结果。

先用变动路径、调用者和原失败选行。交接时核实 HEAD、未跟踪和删除项、验收副本摘要，历史任务先查[当前进度](../../../docs/development/governance-execution.md#当前进度)，按编号回查原判。已确认范围直接沿用，仅新增的可观察差异另案。引用同一份输入清单和已读章节，统计、链接、XML 对账交给轻量执行器。跨协议、数据迁移或竞争证据矛盾时再升级复核。开发与独立 QA 分开留证。

涉及登记、锁、远端状态、历史编解码或延迟队列时，按[故障对照](../../../docs/development/skill-validation.md#故障对照)选相关反例。先查当前调用和原测试，历史审计行号只定位当时实现。

下表的边界指[模块边界](../../../docs/architecture/boundaries.md)，数据指[数据规则](../../../docs/development/data-rules.md)，接口指[接口与质量](../../../docs/development/api-rules.md)。涉及外部行为或其实现时前后应用 [API 保护](../voglander-api-contract/SKILL.md)。工程检查按[门禁与对账](../voglander-governance/SKILL.md)核必需项，表中场景按影响选取。

|任务|规范与复用|验证重点及入口|
|---|---|---|
|新功能、简单 CRUD|边界 ARC-01，数据 ORM-01/MGR-01，接口 WEB-01。先查同域装配和 Manager|参数默认值、空值、重复、分页、写后查询与拒绝后不变|
|复杂领域、跨表流程|边界 SVC-01/ASYNC-01，数据 TX-01。领域 Service 编排|部分失败、补偿、领取、重试、取消、迟到结果、SSE 顺序与接口终态|
|小 Bug、补测试|工作流 §5、接口 TEST-01、FLOW-01 选测清单|只跑原失败、直接依赖和受影响正反例、回读，保留必需检查|
|接口调整、内部模型重构|接口 API-01/WEB-01/MODEL-01/ERR-01|原版与候选同输入比较，含未登录、越权、非法参数和序列化差异|
|数据库字段、旧库升级|数据 DB-01/ORM-01，接口 CFG-01|模拟新旧数据、存储失败和幂等重试，核接口回读。发布前的迁移与恢复证据另核|
|设备协议、媒体接入|边界 SPI-01/MEDIA-01/ASYNC-01|模拟注册冲突、拒绝、建停流、重开、回调乱序与资源回收|
|推流状态、启动开关|边界 MEDIA-01，接口 CFG-01|远端空响应、节点缺失、本地状态和开关缺省行为|
|缓存、事务、锁|数据 LOCK-01/TX-01/MGR-01|模拟缓存过期、超时、租期易主与并发换代，核错误、幂等和状态|
|代码重构、PR 规范审查|边界 ARC-01、接口 CODE-01，按差异叠加上列|原调用者与异常行为，核对应工程检查和契约差分|
|历史违规治理|按[债务流程](../voglander-debt/SKILL.md)取原判及退出条件|原行为、指纹计数和已授权的清退证据|
|核对 CI、合入 dev 或完整合入主干|按[交付核对](references/operations.md#后端合并与自动检查)区分触发事件与必需检查|锁定来源和目标提交，回读合并结果，分开报告已合入、仍在跑和实际阻塞项|
|仅文档|CODE-01，核示例及相对引用|git diff --check，python3 -B scripts/governance/gate.py docs，另查扫描外链接|

## 现有专项的交接

按当前工作区约定交接。专项、菜单与工具转接均不扩大测试、写库、重启、外发或部署授权。

- 菜单与角色权限查[菜单维护](references/menu.md)的模型和权限规则。用 Mock 新旧数据请求菜单与授权接口，核角色可见性、父子归属和拒绝，跳过实库升级和浏览器操作。
- 信令与启动排障用已有脱敏日志，按实例、版本、时间窗和 callId 关联[信令](references/sip.md)或[日志](references/logs.md)。国标重开用 Mock 对端触发旧回调，核新会话与回收状态。
- 仅当用户明确要求对应真实验收时，才选[公共环境](references/e2e.md#公共环境)、[快速重开](references/e2e.md#国标停流和快速重开)、[ONVIF](references/onvif.md)、[运行指南](references/runbook.md)及[验收判据](references/gates.md)中指定的部分。前端、联调另需明确要求。
- 派发、独立 QA 和交付按[工作区交接](references/operations.md)核开发与 QA 身份、同一 SHA、同版输入和原 PR 回执。[通用流程](references/delivery.md)仅供适用步骤参考。合入、部署、发布分别核授权。5090 仅按 AGENTS.md 明确请求处理。
