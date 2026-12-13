# 后端测试指南

[后端开发指南](../README.md) · [开发工作流](../workflow.md) · [分层测试规范](specification.md) · [快速参考](quick-reference.md)

下列分层规范和示例沿用 Voglander 1.0.10 的测试约定。使用前，请核对目标分支的测试基类、Maven Profile 和外部服务配置。历史合规审计与修复报告可从 Git 历史查阅。

## 按测试对象选模板

| 测试对象 | 1.0.10 推荐方式 | 规范与示例 |
| --- | --- | --- |
| GB28181 Handler、Command、Notifier | Mockito 单元测试 | [第 3 章，SIP 协议层](specification.md#3-sip协议层测试规范) |
| Controller、Service | Mockito 单元测试，隔离下层依赖 | [第 4.2、4.3 节，业务层](specification.md#4-业务层测试规范) |
| Manager 同步操作 | 继承 `BaseTest`，核对事务回滚 | [第 4.4.1 节，同步操作](specification.md#441-同步操作basetest) |
| Manager 异步操作 | 继承 `BaseAsyncTest`，记录并清理测试数据 | [第 4.4.2 节，异步操作](specification.md#442-异步操作baseasynctest) |
| 端到端流程 | 继承 `BaseE2eTest`，显式清理跨请求数据 | [第 5 章，集成测试](specification.md#5-集成测试规范) |

首次编写测试时，可先看[基类选择矩阵](specification.md#22-测试基类选择矩阵)，再对照[测试模板](specification.md#11-测试模板快速参考)和[环境隔离配置](specification.md#6-测试环境隔离)。

## 执行与排错

| 要解决的问题 | 查阅位置 |
| --- | --- |
| 同步测试改为异步后如何清理数据 | [唯一标识与数据清理](specification.md#7-测试数据管理) |
| 如何选择 Maven 命令、分组、并发参数和 CI 阶段 | [测试执行策略](specification.md#8-测试执行策略) |
| 如何处理 Bean 冲突、SQLite 锁和端口占用 | [故障排查指南](specification.md#85-故障排查指南) |
| Redis、PostgreSQL、ZLM 依赖如何隔离或按条件执行 | [外部依赖过滤机制](external-dependencies.md) · [本地开发步骤](external-dependencies.md#7-本地开发最佳实践) |
| 集成测试为什么跳过，报告中如何区分跳过与失败 | [报告差异](external-dependencies.md#5-测试报告差异) · [Assumptions 排查](external-dependencies.md#8-故障排查) |

小 Bug 从复现到独立 QA、返修、提交、PR 和合入 `dev` 每次只跑关联测试。按[工作流 §5](../workflow.md#5-阶段五验收门控)记录直接影响和选例依据，补齐缺少的自动化，在[选测清单](../../../scripts/backend-regression/README.md)列出具体方法。以下命令在后端仓库根目录执行。

```bash
# 按方法复现和复验，替换为本单目标
mvn test -pl voglander-web -am -Dsurefire.failIfNoSpecifiedTests=false -Dtest=ConfigBootSmokeTest#inteYaml_noDuplicateKeys_loadsClean

# 单独验证测试环境或设备通道管理
mvn test -pl voglander-web -am -Dtest=ConfigBootSmokeTest -Dsurefire.failIfNoSpecifiedTests=false
mvn test -pl voglander-web -am -Dtest=DeviceChannelManagerTest -Dsurefire.failIfNoSpecifiedTests=false

# 仅完整回归使用整套、并行和聚合覆盖率命令
mvn test
mvn test -DforkCount=2
./generate-coverage-report.sh
```

指定测试类时，`-Dsurefire.failIfNoSpecifiedTests=false` 允许上游模块没有匹配的测试。请核对 `voglander-web/target/surefire-reports` 本次产生的 XML，逐方法确认实跑、通过、错误、失败和跳过数。空选、漏跑和跳过均不能通过。

如需检查本地外部服务，可在隔离环境使用 `redis-cli ping` 和 `psql -h localhost -U postgres -c "SELECT 1"`，按实际配置调整地址和账号。

## 提交前清单

- [ ] 原失败已复验，关联成功、权限、拒绝和状态回读有证据。范围变更只补新增影响，保留 GitHub 必需检查。
- [ ] 涉及接口 JSON Mock 时，使用 Apifox 中 Voglander 项目的脱敏导出，核对来源版本和 SHA-256。
- [ ] 按测试层级选择基类。协议层和 Controller 单元测试使用 Mockito，Manager 集成测试使用对应基类。
- [ ] 用 `UniqueKeyFactory` 生成独立标识。启动 HTTP 服务时使用 `RANDOM_PORT`。
- [ ] 核对 `TestRedisConfig`、`CacheTestConfig` 和本地 SSE 配置。依赖真实服务的测试明确可执行条件及跳过原因。
- [ ] 按分层边界隔离外部 Wrapper。Manager 集成测试按需用 `@MockitoBean` 替代 Assembler，以 `thenAnswer` 和 FastJSON2 模拟转换，注入真实的 `IService`。
- [ ] 同步测试确认事务回滚。异步测试在 `@AfterEach` 显式清理，端到端测试清理所有写入的数据。
- [ ] 用例名称表达场景和预期，按 Given、When、Then 组织步骤，断言返回值、状态变化和必要的调用次数。
