# Voglander 项目约束

## API-01 最高优先级

**严格保持已有 API 和外部集成协议兼容。** 内部重构用适配层保留路由、方法、入参及默认值、JSON 类型与空值、AjaxResult、分页、枚举、时间与编码、HTTP 和业务错误、认证授权、SSE/WebSocket、文件及媒体流行为。不得要求前端配合改造。若修复必然改变外部行为，列出旧值、新值和影响，单独等明确决策。保留业务语义、历史数据、部署配置和 GB28181、SIP、ONVIF、ZLM 兼容性。详见[接口规则](docs/development/api-rules.md)。

## 开发入口

项目内开发、修复、重构、补测、审查、工程文档、SIP 与日志排障、菜单维护、端到端验收及交付任务，先读[统一入口](.agents/skills/voglander-development/SKILL.md)，按命中行加载，已读不重复。可手动用 `$voglander-development`，技能未列出或未触发时按链接直接读取。专项请求可直达[门禁选测](.agents/skills/voglander-governance/SKILL.md)、[API 契约](.agents/skills/voglander-api-contract/SKILL.md)、[历史清退](.agents/skills/voglander-debt/SKILL.md)。

1. 从[规范总索引](docs/development/README.md)按影响选读。结构变化先读[架构总览](docs/architecture/overview.md)和[模块边界](docs/architecture/boundaries.md)。搜索同业务实现和模板，确认模型归属、调用链、数据与接口影响。功能开发按[工作流](docs/development/workflow.md)提出 **Check 关键点**，等待确认，再设计、自审、从底向上红绿重构。同一问题失败三次重新诊断。
2. 简单 CRUD 由 Controller 经装配调用 Manager，复杂流程交给领域 Service。两者都不得直接使用持久化 Service、Mapper、JDBC 或 DO。复用[事务、缓存与锁入口](docs/development/data-rules.md)，禁止平行基础设施和临时生产路径。协议走 ProtocolEventHandler、DeviceCommandService 或 MediaProtocolHandler，保留分片顺序、callId 会话和事件驱动 SSE。禁用前缀猜测和实验约定识别生产设备。
3. 交付前核对[门禁清单](docs/development/gates.md)、契约差异和真实测试报告，说明修改、风险与未验证项。不得提交凭据、生成数据库或本地覆盖配置。提交采用 Conventional Commits，PR 关联 Issue/规格，写明问题、方案、验证和库表、配置、协议影响，界面变更附截图。

## 5090 新建会话

仅在用户明确要求代建 5090 会话时，默认通过 SSH 在指定项目目录运行 `codex exec --json`，沿用主机已配置的 full-access，记录 thread_id、核对实际权限并返回会话链接。桌面 create_thread 曾回落到 workspace-write。遵守本次指定权限和环境策略，不改已有会话权限，不扩大授权。

## 验收与交付

**后端独立验收。** 默认只验后端。用 Apifox 或自动化工具请求隔离候选的真实接口，核对响应、鉴权和状态回读。接口样例在 Apifox 维护，前端副本有差异时交付场景 ID、版本、摘要和差异证据。除非用户明确要求前端或联调，不改前端仓库、不跑页面或截图回归，也不把前端进度作为后端通过条件。拉流异常用 FFmpeg 分别检查上游和代理输出的实际视频帧，再核对 ZLM、会话和回收状态。详见[工作流 §5](docs/development/workflow.md#后端独立验收)。

**设备和媒体默认复用。** Mac 上的后端自验和独立 QA 默认复用 [`vog-shared` 公共 ZLM、模拟设备与合成流](.agents/skills/voglander-development/references/e2e.md#公共环境)。公共后端 `28181` 仅验证其实际运行版本，先核对提交和制品。其他候选需要接收注册或回调时，复用同版镜像并隔离 SIP 上级、Hook 和业务数据。常驻视频可并发读取，国标单通道先查空闲再串行使用，只清理本轮资源。普通接口不附加媒体检查。

**[国标直播快速重开](.agents/skills/voglander-development/references/e2e.md#国标停流和快速重开)。** 公共链路可在 `.vog-ci/shared-media/` 运行 `python3 -B check.py gb --twice` 自检。验收时确认目标会话、RTP 监听和媒体流都已回收，立即重开同一通道。两次 Call-ID 应不同，FFmpeg 每次至少解出 10 帧，最后再次核对回收。

**小 Bug 每次只跑关联测试。** 复现、开发自验、独立 QA、返修、提交、提 PR 和合入 `dev` 都按 Issue 选到具体方法或场景。先登记原失败、影响的接口、状态与直接依赖，缺用例就补。验证相关正常、拒绝和状态回读，用本轮报告逐项核对实跑、通过、失败和跳过。空选、漏跑或跳过不得放行。范围变化只补新增影响，不追加全量 Maven、聚合覆盖率、Apifox 或跨端回归。保留 GitHub 必需检查。按[工作流 §5](docs/development/workflow.md#5-阶段五验收门控)和[选测清单](scripts/backend-regression/README.md)随修复提交 `.github/backend-tests/<Issue号>.json`。

选测所需依赖独立提供，Redis 不可用导致的跳过不算通过。涉及派发、GitHub/HiFox 交接、独立验收、dev 合入或 Mac 部署时，先读[开发交付闭环](.agents/skills/voglander-development/references/delivery.md)，按 Voglander 服务配置执行。模拟器和 SDK 用各自配置。执行器、范围与 PR 回执按[工作流 §5](docs/development/workflow.md#5-阶段五验收门控)记录候选 SHA、实测项、复用依据和未测项。合入、部署和发布分别核对授权。

## 接口 JSON Mock

- 所有接口 JSON Mock 统一在 Apifox 的 Voglander 项目维护，覆盖页面、组件、共享登录、用户信息、权限、菜单、错误响应和脚本内联样例。新增或修订先更新 Apifox，仓库只保留可追溯的脱敏导出或生成物，禁止手写或修改本地接口样例。
- 在私有交接记录中保存项目、分支、接口、示例或用例 ID 与场景 ID 的对应关系及导出版本。两端各持同版脱敏业务 JSON 的独立副本，按原始字节核对相同的 SHA-256。格式转换另记生成方式和产物摘要。
- 前端离线按场景 ID 引用响应，本地维护操作、时序和视觉断言。后端隔离外部依赖，调用真实候选接口，核对请求、响应、权限、错误及状态变化。
- 迁移存量样例前保留原输入和失败证据，逐项复核差异，在 Apifox 补齐并回读后再替换。未对齐项标明缺口，仅供历史复现，不能作为协议通过的依据。
