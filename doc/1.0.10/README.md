# Voglander 1.0.10 测试文档索引

[版本档案](../README.md) · [开发工作流](../DEVELOPMENT_WORKFLOW.md) · [分层测试规范](TESTING_SPECIFICATION.md) · [快速参考](TESTING_QUICK_REFERENCE.md)

本文整理 1.0.10 的测试约定和审计记录。跨版本使用示例前，请核对目标分支的测试基类、Maven Profile 和外部服务配置。

## 按测试对象选模板

| 测试对象 | 1.0.10 推荐方式 | 规范与示例 |
| --- | --- | --- |
| GB28181 Handler、Command、Notifier | Mockito 单元测试 | [第 3 章，SIP 协议层](TESTING_SPECIFICATION.md#3-sip协议层测试规范) |
| Controller、Service | Mockito 单元测试，隔离下层依赖 | [第 4.2、4.3 节，业务层](TESTING_SPECIFICATION.md#4-业务层测试规范) |
| Manager 同步操作 | 继承 `BaseTest`，核对事务回滚 | [第 4.4.1 节，同步操作](TESTING_SPECIFICATION.md#441-同步操作basetest) |
| Manager 异步操作 | 继承 `BaseAsyncTest`，记录并清理测试数据 | [第 4.4.2 节，异步操作](TESTING_SPECIFICATION.md#442-异步操作baseasynctest) |
| 端到端流程 | 继承 `BaseE2eTest`，显式清理跨请求数据 | [第 5 章，集成测试](TESTING_SPECIFICATION.md#5-集成测试规范) |

首次编写测试时，可先看[基类选择矩阵](TESTING_SPECIFICATION.md#22-测试基类选择矩阵)，再对照[测试模板](TESTING_SPECIFICATION.md#11-测试模板快速参考)和[环境隔离配置](TESTING_SPECIFICATION.md#6-测试环境隔离)。

## 执行与排错

| 要解决的问题 | 查阅位置 |
| --- | --- |
| 同步测试改为异步后如何清理数据 | [唯一标识与数据清理](TESTING_SPECIFICATION.md#7-测试数据管理) |
| 如何选择 Maven 命令、分组、并发参数和 CI 阶段 | [测试执行策略](TESTING_SPECIFICATION.md#8-测试执行策略) |
| 如何处理 Bean 冲突、SQLite 锁和端口占用 | [故障排查指南](TESTING_SPECIFICATION.md#85-故障排查指南) |
| Redis、PostgreSQL、ZLM 依赖如何隔离或按条件执行 | [外部依赖过滤机制](EXTERNAL_DEPENDENCY_TESTING.md) · [本地开发步骤](EXTERNAL_DEPENDENCY_TESTING.md#7-本地开发最佳实践) |
| 集成测试为什么跳过，报告中如何区分跳过与失败 | [报告差异](EXTERNAL_DEPENDENCY_TESTING.md#5-测试报告差异) · [Assumptions 排查](EXTERNAL_DEPENDENCY_TESTING.md#8-故障排查) |

以下命令从后端仓库根目录执行，按所需范围选用。

```bash
# 运行测试套件
mvn test

# 单独验证测试环境或设备通道管理
mvn test -pl voglander-web -am -Dtest=ConfigBootSmokeTest -Dsurefire.failIfNoSpecifiedTests=false
mvn test -pl voglander-web -am -Dtest=DeviceChannelManagerTest -Dsurefire.failIfNoSpecifiedTests=false

# 并行执行与聚合覆盖率
mvn test -DforkCount=2
./generate-coverage-report.sh
```

指定测试类时，`-Dsurefire.failIfNoSpecifiedTests=false` 允许上游模块没有匹配的测试。请核对 `voglander-web` 的报告，确认目标用例实际执行。

如需检查本地外部服务，可在隔离环境使用 `redis-cli ping` 和 `psql -h localhost -U postgres -c "SELECT 1"`，按实际配置调整地址和账号。

## 提交前清单

- [ ] 按测试层级选择基类。协议层和 Controller 单元测试使用 Mockito，Manager 集成测试使用对应基类。
- [ ] 用 `UniqueKeyFactory` 生成独立标识。启动 HTTP 服务时使用 `RANDOM_PORT`。
- [ ] 核对 `TestRedisConfig`、`CacheTestConfig` 和本地 SSE 配置。依赖真实服务的测试明确可执行条件及跳过原因。
- [ ] 按分层边界隔离外部 Wrapper。Manager 集成测试按需用 `@MockitoBean` 替代 Assembler，以 `thenAnswer` 和 FastJSON 模拟转换，注入真实的 `IService`。
- [ ] 同步测试确认事务回滚。异步测试在 `@AfterEach` 显式清理，端到端测试清理所有写入的数据。
- [ ] 用例名称表达场景和预期，按 Given、When、Then 组织步骤，断言返回值、状态变化和必要的调用次数。

## 2026-07-14 审计与复核

[合规审计报告](TEST_COMPLIANCE_AUDIT_REPORT.md)检查了 146 个测试文件，初审通过 141 个，标记 5 个。[修复报告](TEST_COMPLIANCE_FIX_REPORT.md)记录了 2 个 Manager 测试调整、2 个协议层端到端测试迁移，以及 1 个 Controller 误报。报告中复核的 21 个测试全部通过。这些数据只对应当次审计。
