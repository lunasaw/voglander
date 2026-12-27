# Voglander 项目约束

## API-01 最高优先级

**严格保持已有 API 和外部集成协议兼容。** 内部重构用适配层保留路由、方法、入参及默认值、JSON 类型与空值、AjaxResult、分页、枚举、时间与编码、HTTP 和业务错误、认证授权、SSE/WebSocket、文件及媒体流行为。不得要求前端配合改造。若修复必然改变外部行为，列出旧值、新值和影响，单独等明确决策。保留业务语义、历史数据、部署配置和 GB28181、SIP、ONVIF、ZLM 兼容性。详见[接口规则](docs/development/api-rules.md)。

## 国标 SIP 口令

所有环境的国标 SIP 设置均直接收发 JSON 字段 `password`，前后端无需额外的应用层加解密。新提交或首次生成的 SIP 口令按明文保存，不要求配置 `VOG_JWT_SECRET`。只修改其他字段时保留原口令。历史密文仅用原密钥兼容读取，读取失败不得覆盖原文件。

保留 HTTPS、站点管理员校验、响应禁止缓存和配置文件 `0600` 权限。配置概览与保存响应只返回口令是否已配置，仅管理员主动查看时返回口令。禁止将口令写入日志、提交仓库或放入公开备份。该约定仅适用于国标 SIP 设置，不改变登录、JWT 签名及设备鉴权。

## 协作入口

从需求推进到交付或接续已有任务时，用 [`$voglander-workflow`](.agents/skills/voglander-workflow/SKILL.md) 判断当前阶段、待确认项和下一步。单项任务直接按下方入口执行。

接需求、改契约、开发、评审、验收或交接时，先读本仓的[公共协作 Skill](.agents/skills/contract-collaboration/SKILL.md)，再读[本仓专业 Skill](.agents/skills/voglander-development/SKILL.md)。即使工具未自动发现 Skill，也按相对路径读取。以当前候选为准，保留本仓兼容约束和必需检查。

- **契约先行。** HTTP 接口与 JSON Mock 先在 Apifox 评审，协议与 SDK 先锁定版本化契约。受影响的提供方和消费方确认版本、场景及 SHA-256 后再独立开发。
- **独立验收。** 使用本仓候选和隔离依赖，开发自验与独立 QA 分别留证。功能回放不做视觉验收，截图只供定位。仅用户明确要求时另做视觉复验。
- **跨仓交接。** 按公共模板逐仓记录完整提交 SHA、输入摘要、兼容范围、实跑与未测项、关联 PR 和回退版本。合并前确认检查通过和自动发布影响。合入、联调、发包、部署分别核对授权。

## 开发入口

项目内开发、修复、重构、补测、审查、工程文档、SIP 与日志排障、菜单维护、端到端验收及交付任务，按上述协作入口进入[后端开发流程](.agents/skills/voglander-development/SKILL.md)，按命中行加载，已读不重复。可手动用 `$voglander-development`，技能未列出或未触发时按链接直接读取。专项请求可直达[门禁选测](.agents/skills/voglander-governance/SKILL.md)、[API 契约](.agents/skills/voglander-api-contract/SKILL.md)、[历史清退](.agents/skills/voglander-debt/SKILL.md)。

1. 从[规范总索引](docs/development/README.md)按影响选读。结构变化先读[架构总览](docs/architecture/overview.md)和[模块边界](docs/architecture/boundaries.md)。搜索同业务实现和模板，确认模型归属、调用链、数据与接口影响。功能开发按[工作流](docs/development/workflow.md)提出 **Check 关键点**，等待确认，再设计、自审、从底向上红绿重构。同一问题失败三次重新诊断。
2. 简单 CRUD 由 Controller 经装配调用 Manager，复杂流程交给领域 Service。两者都不得直接使用持久化 Service、Mapper、JDBC 或 DO。复用[事务、缓存与锁入口](docs/development/data-rules.md)，禁止平行基础设施和临时生产路径。协议走 ProtocolEventHandler、DeviceCommandService 或 MediaProtocolHandler，保留分片顺序、callId 会话和事件驱动 SSE。禁用前缀猜测和实验约定识别生产设备。
3. 交付前核对[门禁清单](docs/development/gates.md)、契约差异和本轮测试报告，说明修改、风险与未验证项。不得提交凭据、生成数据库或本地覆盖配置。提交采用 Conventional Commits，PR 关联 Issue/规格，写明问题、方案、验证和库表、配置、协议影响，界面变更附截图。

## 5090 新建会话

仅在用户明确要求代建 5090 会话时，默认通过 SSH 在指定项目目录运行 `codex exec --json`，沿用主机已配置的 full-access，记录 thread_id、核对实际权限并返回会话链接。桌面 create_thread 曾回落到 workspace-write。遵守本次指定权限和环境策略，不改已有会话权限，不扩大授权。

## 验收与交付

**后端默认只做 Mock 数据的接口契约测试。** 开发、复现、自验、独立 QA、返修、PR 和合入 `dev` 均按 Issue 选受影响的接口。用同版 Apifox 脱敏样例，通过 MockMvc 等进程内入口调用候选。Mock 数据、存储、缓存、时钟、设备、媒体及外部服务，保留请求绑定与校验、适用的鉴权链、被测业务、异常映射和序列化。禁止直接返回预制响应充当实测。按[工作流 §5](docs/development/workflow.md#后端独立验收)验证成功、拒绝、异常、写后回读和异步终态。

**小 Bug 每次只跑关联测试。** 先登记原失败、接口、状态和直接依赖，选到方法或场景，缺场景先补契约。随修复按[选测说明](scripts/backend-regression/README.md)维护 `.github/backend-tests/<Issue号>.json`。核对实跑、通过、失败、错误、跳过和未覆盖项，空选、漏跑或跳过不得放行。影响扩大只补新增项。保留既有测试与 GitHub 必需检查，分开记录契约测试、独立 QA、CI 和真实验收。新发现且不影响交付和数据安全的问题只登记。

**真实验收和全量分别按用户明确要求执行。** “全部修复”“验收”和合入都不触发真实或全量验收。“全量契约测试”仍用 Mock。只有用户明确要求真实验收时，才按指定范围查[真实环境手册](.agents/skills/voglander-development/references/e2e.md)。日常不启用公共栈、数据库、Redis、设备、媒体或浏览器。前端和联调另需明确要求，后端独立结论不依赖前端进度。

**交接遵循工作区约定。** [交付手册](.agents/skills/voglander-development/references/delivery.md)、菜单和其他工具的转接说明不能扩大范围。开发与独立 QA 分别按完整候选 SHA 和同版输入留证。按[工作流 §5](docs/development/workflow.md#5-阶段五验收门控)记录执行者、范围、复用依据和未测项。合入、部署和发布分别核对授权。

## 接口 JSON Mock

- 新需求按[共享契约流程](docs/development/apifox-contract.md)先在 Apifox 评审并发布契约，两个仓库各自合入同版快照后再独立开发。更新共享契约与生产实现分开提 PR。开发不依赖前端检出或服务，CI 只读核对双方的锁和快照。

- 所有接口 JSON Mock 统一在 Apifox 的 Voglander 项目维护，覆盖页面、组件、共享登录、用户信息、权限、菜单、错误响应和脚本内联样例。新增或修订先更新 Apifox，仓库只保留可追溯的脱敏导出或生成物，禁止手写或修改本地接口样例。
- 在私有交接记录中保存项目、分支、接口、示例或用例 ID 与场景 ID 的对应关系及导出版本。两端各持同版脱敏业务 JSON 的独立副本，按原始字节核对相同的 SHA-256。格式转换另记生成方式和产物摘要。
- 前端离线按场景 ID 引用响应，本地维护操作、时序和功能断言。后端将样例作为输入与断言依据，进程内核对候选接口的实际输出和状态变化。摘要不符时保留双方输入及失败证据，不手改期望或转跑真实环境。
- 迁移存量样例前保留原输入和失败证据，逐项复核差异，在 Apifox 补齐并回读后再替换。未对齐项标明缺口，仅供历史复现，不能作为协议通过的依据。
