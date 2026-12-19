# 后端测试指南

[后端开发指南](../README.md) · [开发工作流](../workflow.md) · [分层测试规范](specification.md) · [快速参考](quick-reference.md)

**日常默认只做 Mock 数据的接口契约测试。** 按[工作流 §5](../workflow.md#后端独立验收)使用同版 Apifox 脱敏样例，在进程内通过 MockMvc 等入口调用候选。保留绑定、校验、适用的认证授权链、被测业务、异常映射与序列化。Mock 数据、存储、缓存、时钟、设备、媒体和外部服务。缺场景先补契约，不用样例直接生成被测响应。

以下分层示例用于维护既有测试，沿用 Voglander 1.0.10 的约定。保留 GitHub 必需检查，单独核对实跑结果。只有用户明确要求真实验收时才按指定范围启用外部依赖。全量另需明确要求，全量契约测试仍用 Mock。

## 按测试对象选模板

| 测试对象 | 适用方式 | 规范与示例 |
| --- | --- | --- |
| 日常后端接口 | 进程内请求，写后查询，拒绝后核对未改变 | [接口契约与可控回调](../workflow.md#后端独立验收) |
| GB28181 Handler、Command、Notifier | Mockito 单元测试 | [第 3 章，SIP 协议层](specification.md#3-sip协议层测试规范) |
| Controller、Service | Mockito 单元测试，隔离下层依赖 | [第 4.2、4.3 节，业务层](specification.md#4-业务层测试规范) |
| Manager 同步操作 | 继承 `BaseTest`，核对事务回滚 | [第 4.4.1 节，同步操作](specification.md#441-同步操作basetest) |
| Manager 异步操作 | 继承 `BaseAsyncTest`，记录并清理测试数据 | [第 4.4.2 节，异步操作](specification.md#442-异步操作baseasynctest) |
| 端到端流程 | 继承 `BaseE2eTest`，显式清理跨请求数据 | [第 5 章，集成测试](specification.md#5-集成测试规范) |

维护集成测试时可查[基类选择矩阵](specification.md#22-测试基类选择矩阵)，再对照[测试模板](specification.md#11-测试模板快速参考)和[环境隔离配置](specification.md#6-测试环境隔离)。

## 执行与排错

日常只运行选中的进程内契约方法。服务、端口与实库排错仅供已明确指定的真实验收或排查已有 CI 结果时参考。

| 要解决的问题 | 查阅位置 |
| --- | --- |
| 同步测试改为异步后如何清理数据 | [唯一标识与数据清理](specification.md#7-测试数据管理) |
| 如何选择 Maven 命令、分组、并发参数和 CI 阶段 | [测试执行策略](specification.md#8-测试执行策略) |
| 如何处理 Bean 冲突、SQLite 锁和端口占用 | [故障排查指南](specification.md#85-故障排查指南) |
| Redis、PostgreSQL、ZLM 依赖如何隔离或按条件执行 | [外部依赖过滤机制](external-dependencies.md) · [本地开发步骤](external-dependencies.md#7-本地开发最佳实践) |
| 集成测试为什么跳过，报告中如何区分跳过与失败 | [报告差异](external-dependencies.md#5-测试报告差异) · [Assumptions 排查](external-dependencies.md#8-故障排查) |

小 Bug 从复现到独立 QA、返修、提交、PR 和合入 `dev` 每次只跑关联测试。按[工作流 §5](../workflow.md#5-阶段五验收门控)记录直接影响和选例依据，补齐缺少的自动化，在[选测清单](../../../scripts/backend-regression/README.md)列出具体方法。下例的 `CONTRACT_METHODS` 代表本轮登记的完整类名和方法名，按 `类名#方法名` 逐项列出，以逗号分隔。运行前确认所有选中用例均在进程内使用 Mock 数据。

```bash
mvn test -pl voglander-web -am -Dsurefire.failIfNoSpecifiedTests=false "-Dtest=${CONTRACT_METHODS:?}"
```

指定测试类时，`-Dsurefire.failIfNoSpecifiedTests=false` 允许上游模块没有匹配的测试。请核对 `voglander-web/target/surefire-reports` 本次产生的 XML，逐方法确认实跑、通过、错误、失败和跳过数。空选、漏跑和跳过均不能通过。

仅在用户指定的真实验收涉及相应服务时，按[外部依赖指南](external-dependencies.md)核对隔离条件。完整回归与聚合覆盖率见[工程选测说明](../../../scripts/backend-regression/README.md)，不因契约场景数增加自动执行。

## 提交前清单

- [ ] 原失败已复验，关联成功、权限、拒绝和状态回读有证据。范围变更只补新增影响，保留 GitHub 必需检查。
- [ ] 涉及接口 JSON Mock 时，使用 Apifox 中 Voglander 项目的脱敏导出，核对来源版本和 SHA-256。
- [ ] 核对 Mock 的边界。参数绑定、适用鉴权、业务实现、异常映射和响应编码实际执行，拒绝或失败后确认接口状态。
- [ ] 并发与异步使用独立标识、可控时钟与回调，断言取消、重试、迟到与终态。清理本次数据和订阅。
- [ ] 开发、独立 QA、必需 CI 与获准的真实验收分别留证。列出失败、错误、跳过、未覆盖项和复验条件。
- [ ] 用例名称表达场景和预期，按 Given、When、Then 组织步骤，断言返回值、状态变化和必要的调用次数。
