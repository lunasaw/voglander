---
name: voglander-development
description: Voglander 仓库日常需求入口。新增设备管理等业务功能、调整数据或协议、修复缓存和媒体状态、重构、补测试、审查 PR 或更新工程文档、排查 SIP/日志、维护菜单、后端独立验收、复用公共 ZLM 与模拟设备、端到端验收和交付时，定位实现并按影响选规范、门禁和验收证据。
---

# 从一句需求到验收

从仓库根目录看 AGENTS.md、git status --short -uall 和[规范索引](../../../docs/development/README.md)。区分已有修改和本单增量。按下表匹配意图及实际调用链，合并命中行，同阶段、同候选、同执行者和输入下去重，保留红绿复验与独立 QA。专项可直接进入，完成后交回当前任务，不递归路由。

纯文档直接走末行。仅排障、交接或独立验收时直接查下方专项，不加载无关架构资料。业务改动和审查先按[架构分析](references/impact.md)查源码。按[工作流](../../../docs/development/workflow.md)调研，功能开发给出 Check（范围、已核实的类#方法、外部行为、拟选门禁与场景、风险与待决项），等确认再设计、自审、从底向上红绿重构。沿用已确认决定。未指定的上限、权限、空值等先查同域约定，区分建议和既有事实，不凭空设默认值。小 Bug 先锁定原失败和影响。审查只按真实差异列位置、严重度、复现和测试缺口，不擅改。只读任务给出拟执行项，不能记作实跑。

## 场景、规则与选测

先用变动路径、调用者和原失败选行。交接时核实 HEAD、未跟踪和删除项、验收副本摘要，历史任务先查[当前进度](../../../docs/development/governance-execution.md#当前进度)，按编号回查原判。已确认范围直接沿用，仅新增的可观察差异另案。引用同一份输入清单和已读章节，统计、链接、XML 对账交给轻量执行器。跨协议、数据迁移或竞争证据矛盾时再升级复核。开发与独立 QA 分开留证。

涉及登记、锁、远端状态、历史编解码或延迟队列时，按[故障对照](../../../docs/development/skill-validation.md#故障对照)选相关反例。先查当前调用和原测试，历史审计行号只定位当时实现。

下表的边界指[模块边界](../../../docs/architecture/boundaries.md)，数据指[数据规则](../../../docs/development/data-rules.md)，接口指[接口与质量](../../../docs/development/api-rules.md)。仅选相应章节。触及外部行为或其内部实现时前后应用 [API 保护](../voglander-api-contract/SKILL.md)。执行时按[门禁与对账](../voglander-governance/SKILL.md)收窄下列候选组，quick 已执行的 api 无需重复。小 Bug 优先按方法选测，组名仅作索引（media 还含 ONVIF 删除，redis 含直播、目录和节点，均不等于登记缓存覆盖）。普通 lifecycle 仅诊断，quick 不自动补 sqlite 或 locks。

|任务|规范与复用|验证重点及入口|
|---|---|---|
|新功能、简单 CRUD|边界 ARC-01，数据 ORM-01/MGR-01，接口 WEB-01。先查同域装配和 Manager|校验、重复、分页、增改删回读，quick，设备模板变更看 templates|
|复杂领域、跨表流程|边界 SVC-01/ASYNC-01，数据 TX-01。领域 Service 编排|部分失败、补偿、重试取消、顺序，quick，异步看 async|
|小 Bug、补测试|工作流 §5、接口 TEST-01、FLOW-01 选测清单|只跑原失败、直接依赖和受影响正反例、回读，保留必需检查|
|接口调整、内部模型重构|接口 API-01/WEB-01/MODEL-01/ERR-01|api 和受影响调用者、鉴权拒绝、序列化回放|
|数据库字段、旧库升级|数据 DB-01/ORM-01，接口 CFG-01|static 或覆盖它的 quick，三方言初建、重复升级、保留旧数据、恢复，SQLite 看 sqlite 和发布阻断 release|
|设备协议、媒体接入|边界 SPI-01/MEDIA-01/ASYNC-01|quick，注册冲突、未知协议、建停流与迟到事件，按需 media、async|
|推流状态、启动开关|边界 MEDIA-01，接口 CFG-01|远端空响应、节点缺失、本地状态、启动矩阵，lifecycle 与对应严格用例|
|缓存、事务、锁|数据 LOCK-01/TX-01/MGR-01|提交与回滚、双键回读、租期易主，按影响 redis、locks 及严格用例|
|代码重构、PR 规范审查|边界 ARC-01、接口 CODE-01，按差异叠加上列|原调用者与异常行为，quick，跨层大改评估 full|
|历史违规治理|按[债务流程](../voglander-debt/SKILL.md)取原判及退出条件|原行为、指纹计数、经复核 cleared|
|仅文档|CODE-01，核示例及相对引用|git diff --check，python3 -B scripts/governance/gate.py docs，另查扫描外链接|

## 现有专项的交接

仅在匹配时读对应文件。下游交还证据，诊断本身不授权改码、写库、重启或对外操作。

- 菜单、页面权限 → [菜单维护](references/menu.md)，核角色可见性、拒绝、三库升级，限隔离库。
- 注册握手、信令丢失 → [信令排障](references/sip.md)，核实际加载版本和脱敏 callId 时间线。跨端异常或启动日志 → [日志诊断](references/logs.md)，按实例、时间窗和请求关联归因。
- 后端验收 → 设备和媒体默认[复用 Mac 的 `vog-shared`](references/e2e.md#公共环境)，先核对 `28181` 运行版本和候选，再选择公共实例或同版隔离环境。普通 API 直接验隔离候选，按 Issue 选测。仅明确要求前端或联调才跑页面。
- 国标直播停流、回收后重开或只出一帧 → [快速重开步骤](references/e2e.md#国标停流和快速重开)和[验收判据](references/gates.md)。若新会话提前收到 BYE，按 [SIP 时间线](references/sip.md)核对旧下线事件。
- 派发、GitHub/HiFox、独立 QA、合入 dev、Mac 部署 → [交付闭环](references/delivery.md)，核 Voglander 配置、执行者和同 SHA 回执。外发、合入、部署、发布分别核授权。5090 仅按 AGENTS.md 明确请求处理。
