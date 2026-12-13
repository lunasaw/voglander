# Repository Guidelines

## Project Structure & Module Organization

Voglander is a Java 17/Spring Boot multi-module platform. `voglander-web` owns HTTP/SSE entry points; `voglander-service` domain and live-stream orchestration; `voglander-manager` templates, event sharding, coordination, and node routing; `voglander-repository` persistence/cache. External adapters belong in `voglander-integration`; shared contracts/utilities in `voglander-client` and `voglander-common`.

Use `src/main/java` for code and `src/main/resources` for configuration. Place all tests under `voglander-web/src/test/java/io/github/lunasaw/voglander`. Database scripts live in `sql/`; documentation in [docs/](docs/README.md) and change specifications in `openspec/`.

## Build, Test, and Development Commands

**小 Bug 每次只跑关联测试。** 复现、开发自验、独立 QA、返修、提交、提 PR 和合入 `dev` 都按 Issue 选到具体方法或场景。先登记原失败、影响的接口、状态与直接依赖，缺用例就补。验证相关正常、拒绝和状态回读，用本轮报告逐项核对实跑、通过、失败和跳过。空选、漏跑或跳过不得放行。范围变化只补新增影响，不追加全量 Maven、聚合覆盖率、Apifox 或跨端回归。保留 GitHub 必需检查。按[工作流 §5](docs/development/workflow.md#5-阶段五验收门控)和[选测清单](scripts/backend-regression/README.md)随修复提交 `.github/backend-tests/<Issue号>.json`。

- `mvn clean compile` — compile every module.
- `mvn spring-boot:run -pl voglander-web` — run `ApplicationWeb` locally.
- `mvn test` — run the complete JUnit 5 suite when full regression is in scope.
- `mvn test -pl voglander-web -am -Dsurefire.failIfNoSpecifiedTests=false -Dtest=ConfigBootSmokeTest` — run one test class; append `#methodName` for one method.
- `./generate-coverage-report.sh` — generate aggregate JaCoCo coverage.

SQLite is the local default. Supply isolated dependencies for selected tests. A Redis availability skip does not count as a pass.

## Project Delivery Skill

For Voglander-family work involving project dispatch, GitHub/HiFox handoff, independent acceptance, dev integration, or Mac deployment, read [Development delivery loop](.agents/skills/development-delivery-loop/SKILL.md) before acting. Use the Voglander service profile where relevant; device-simulator and SDK repositories retain independent profiles. The shared loop complements the development workflow below and does not waive its checkpoints.

派发和独立验收按[开发工作流第 5 节](docs/development/workflow.md#5-阶段五验收门控)区分执行器、选择测试范围，并在 PR 回执中注明候选 SHA、实测项、复用依据和未测项。

## Architecture & Development Workflow

Read `docs/architecture/overview.md` before structural changes. Keep Web limited to validation/model conversion, Integration to external adaptation, and persistence in Repository. Extend protocols through `ProtocolEventHandler` (inbound), `DeviceCommandService` (outbound), or `MediaProtocolHandler` (media). Preserve sharded event ordering, `callId`-centred SIP state, Manager cache invalidation, and event-driven SSE.

Follow `docs/development/workflow.md` for features: research code and impact; present **Check 关键点** and await confirmation; design and self-review; implement bottom-up with red-green-refactor TDD; run acceptance gates; report changes, test evidence, risks, and remaining work. After three failed attempts at one issue, reassess the approach.

## Coding Style & Naming Conventions

Use four-space indentation, Java 17, `jakarta.*`, Lombok, and FastJSON2—not Jackson/Gson. Packages begin with `io.github.lunasaw.voglander`. Name models `*DO`, `*DTO`, `*Req`, and `*VO`. Controllers convert through assemblers; Manager APIs expose DTOs, never DOs. Build MyBatis-Plus queries with conditional lambda chains. Use `LocalDateTime` internally and Unix-millisecond web values.

## Testing Guidelines

Name tests `*Test`. Use JUnit 5 and Mockito for controller/service unit tests. Manager/repository tests use `@SpringBootTest` with `BaseTest`; asynchronous and HTTP tests require explicit cleanup, not `@Transactional`. Cover behavior changes and isolate fixtures with unique keys.

## 接口 JSON Mock

- 所有接口 JSON Mock 统一在 Apifox 的 Voglander 项目维护，覆盖页面、组件、共享登录、用户信息、权限、菜单、错误响应和脚本内联样例。新增或修订先更新 Apifox，仓库只保留可追溯的脱敏导出或生成物，禁止手写或修改本地接口样例。
- 在私有交接记录中保存项目、分支、接口、示例或用例 ID 与场景 ID 的对应关系及导出版本。两端各持同版脱敏业务 JSON 的独立副本，按原始字节核对相同的 SHA-256。格式转换另记生成方式和产物摘要。
- 前端离线按场景 ID 引用响应，本地维护操作、时序和视觉断言。后端隔离外部依赖，调用真实候选接口，核对请求、响应、权限、错误及状态变化。
- 迁移存量样例前保留原输入和失败证据，逐项复核差异，在 Apifox 补齐并回读后再替换。未对齐项标明缺口，仅供历史复现，不能作为协议通过的依据。

## Commit & Pull Request Guidelines

Use Conventional Commits: `feat(database): add PostgreSQL support`, `fix(scope): ...`, or `docs: ...`. PRs should explain the problem and solution, list verification, link issues/specifications, and include UI screenshots. Highlight schema, configuration, protocol, or compatibility impacts.

## Security & Protocol Compliance

Never commit credentials, generated databases, or local overrides. Keep secrets in environment-specific configuration. GB28181, SIP, and ONVIF changes must follow their standards; do not infer identifiers through string prefixes or reuse lab-only conventions in production paths.
