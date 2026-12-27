# 统一开发规范

[AI 开发入口与任务矩阵](../../.agents/skills/voglander-development/SKILL.md) · [使用与验证](skill-validation.md)

[项目强制约束](../../AGENTS.md) · [架构总览](../architecture/overview.md) · [开发及交付流程](workflow.md) · [治理自审](governance-review.md)

[国标模拟器与内置媒体联调工作站的固定端口及启动命令](gb-local-integration.md)

后端日常验收按[接口契约测试](workflow.md#后端独立验收)使用 Mock 数据。只有用户明确要求真实验收时才读对应环境步骤，全量另需明确要求。交付、菜单和历史指南沿用这一范围。

**先保留现有外部行为。** 新代码执行专项规则，旧实现先固定契约再逐个迁移。修复若影响已有调用者，停止该项行为变更并记录差异。MUST 强制，MUST NOT 禁止，SHOULD 推荐，MAY 按场景选用。

|任务|按需阅读|规则|
|---|---|---|
|改既有接口、模型或启动行为|[协议兼容、Web、序列化、异常、配置、测试与质量](api-rules.md)|API-01、WEB-01、MODEL-01、ERR-01、CFG-01、TEST-01、CODE-01|
|增模块、编排业务、接协议、处理流和异步任务|[模块边界与扩展点](../architecture/boundaries.md)|ARC-01、SVC-01、SPI-01、MEDIA-01、ASYNC-01|
|查写数据、迁移、事务与缓存|[数据规则与 19 个 JDBC 文件](data-rules.md)|ORM-01、DB-01、MGR-01、LOCK-01、TX-01|
|选测、派发、独立验收、合入与部署|[工作流 §5](workflow.md#5-阶段五验收门控) · [交付闭环](../../.agents/skills/voglander-development/references/delivery.md)|FLOW-01、TEST-01|
|重构与审查|[源码参考](references.md) · [门禁与分批计划](gates.md) · [V01–V61 证据及退出条件](audit-map.md)|按变更反查规则和原判|

规则归属按上表分工。AGENTS.md 管项目红线，专项定义工程要求，工作流管执行，Skill 提供场景步骤。OpenSpec 记录已批准变更的业务范围与验收，历史方案、版本说明和工具提示不能覆盖现行红线。源码用于识别真实行为，不能凭出现频率新增例外。若规范与既有契约冲突，先按 API-01 留兼容层并提交差异决策。

## 日常入口

| 要做的事 | 从这里开始 |
| --- | --- |
| 确定改动涉及哪些模块 | 对照[分层职责](../architecture/overview.md#分层职责)和[重点源码入口](../architecture/overview.md#重点源码入口)，沿设备事件、出站命令、直播或 SSE 链路检查影响。 |
| 开发需求、准备验收 | [开发工作流](workflow.md)列出调研、人工确认、方案自审、实施与验收步骤，附分层检查表和协议约束。 |
| 选择测试基类、执行或排查测试 | [测试指南](testing/README.md)按测试对象列出模板、命令和提交前清单。 |
| 用户明确要求真实验收且涉及协议或播放 | [项目经验与验收手册](project-experience.md)介绍如何隔离任务状态、选择验证环境并逐层排查播放链路。 |

查阅历史方案和报告时，请核对当时的版本、环境和覆盖范围。当前任务的验收范围以已确认的业务场景和适用的工作区约定为准。
