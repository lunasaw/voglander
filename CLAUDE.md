# CLAUDE.md

开发前先读 [AGENTS.md](AGENTS.md)。

按[项目统一入口](.agents/skills/voglander-development/SKILL.md)选择专项资料和门禁。后端默认用 Mock 数据做[进程内接口契约测试](docs/development/workflow.md#后端独立验收)。下文的命令、测试基类和技能转接都不扩大授权。菜单、SIP 和端到端指南中的真实环境步骤仅在用户明确要求真实验收时按指定范围使用，全量另需明确要求。

## 项目概述

Voglander 是基于 Spring Boot 3.5.3 + Java 17 的企业级视频监控平台，支持 GB28181、GT1078、ONVIF 等协议，提供设备管理、实时监控和视频流处理能力。整体采用严格的分层架构与统一的模板方法/装配器模式。

## 开发命令

### 构建和运行
```bash
mvn clean compile                          # 编译
mvn spring-boot:run -pl voglander-web       # 运行主应用（入口 ApplicationWeb）
mvn clean install -pl voglander-common      # 构建特定模块
mvn clean package -pl voglander-web         # 打包
```

### 测试

小 Bug 每次只跑[关联测试](scripts/backend-regression/README.md)。开发和独立 QA 到合入 `dev` 均按方法或场景核对实际报告。漏跑、跳过不得通过。GitHub 必需检查另记。以下为现有工程命令参考，全量契约测试仍用 Mock，不自动运行整套 Maven、覆盖率或外部集成。

```bash
mvn test                                              # 全部测试（集成测试自动跳过或按需执行）
mvn test -pl voglander-web -am -Dsurefire.failIfNoSpecifiedTests=false -Dtest=ConfigBootSmokeTest  # 单个测试类
mvn test -pl voglander-web -am -Dsurefire.failIfNoSpecifiedTests=false -Dtest=ConfigBootSmokeTest#inteYaml_noDuplicateKeys_loadsClean  # 单个测试方法
mvn test -Dspring.profiles.active=test                # 指定 profile

# 集成测试 Profile：显式运行需要外部服务的集成测试
mvn test -Pintegration-tests                          # 激活集成测试，服务不可用时测试失败

# Redis 集成测试：运行时探测 Redis，不可用则 Assumptions.assumeTrue 自动跳过
# 先启动：brew services start redis  或  docker run -p 6379:6379 -d redis
mvn test -Dtest=MediaNodeCacheIntegrationTest

# PostgreSQL 集成测试：类似模式，需要 PostgreSQL 运行
mvn test -Dtest=PostgreSQLIntegrationTest
```

> **测试集中放置**：所有测试（manager / integration / service / controller）统一在
> `voglander-web/src/test/java/io/github/lunasaw/voglander` 下实现，其他模块不建测试目录。
>
> **测试基类选择**：
> - **BaseTest**：同步测试，使用 `@Transactional` 自动回滚，适用于 Manager/Repository 集成测试
> - **BaseAsyncTest**：异步测试（含 `@Async`、`CountDownLatch`、并发操作），无 `@Transactional`，需在 `@AfterEach` 手动清理
> - **BaseE2eTest**：端到端测试，包含 SIP/GB28181 场景
>
> **服务可用性检测**：集成测试使用 `Assumptions.assumeTrue()` 检测外部服务（Redis/PostgreSQL），不可用时自动跳过。
>
> 详细测试指南见[测试文档索引](docs/development/testing/README.md)。

### 覆盖率（JaCoCo 聚合）
```bash
./generate-coverage-report.sh   # clean → test → verify，自动打开报告
# 输出：voglander-coverage-report/target/site/jacoco-aggregate/index.html
```

### 数据库
- 默认 **SQLite**（`app.db` 自动创建），测试用 `test-app.db` + `schema-sqlite.sql`
- 可选 **MySQL**：建库 `voglander` → 执行 `sql/voglander.sql` → 改 `application-repo.yml`
- 可选 **PostgreSQL**：建库 `voglander` → 执行 `sql/voglander-postgresql.sql` → 改 `application-repo.yml`

## 架构与编码

执行[项目约束](AGENTS.md)，按[规范索引](docs/development/README.md)选择专项。单表 CRUD 可直达 Manager，跨域编排走领域 Service。Controller 和领域 Service 均不可直调持久化接口。历史接口保留原契约。下文记录特定版本集成经验，使用前核对当前实现。

## 技术栈

- **Java 17**（强制 `jakarta.*`，非 `javax.*`）、Spring Boot 3.5.3、MyBatis Plus 3.5.5、Dynamic DataSource 4.3.1
- MySQL 8.2.0（生产）/ SQLite（开发测试）、Redis、HikariCP
- **sip-gateway-spring-boot-starter 1.8.0** + GB28181 client/server 1.8.0（取代旧版直接 handler 接入）
- ZLMediaKit-Starter 1.0.10-SNAPSHOT、EasyExcel 4.0.1
- JUnit 5 + Mockito、SkyWalking 9.1.0、SpringDoc 2.8.9

## GB28181 集成架构（sip-gateway 1.8.0，含踩坑点）

### 协议合规铁律（冲突按 API-01 单独决策）

**所有协议层实现必须严格对齐标准协议（GB/T 28181、SIP/RFC 3261、ONVIF 等），禁止凭空臆造规则。**

- **编码/字段/状态机/寻址一律以标准为准**：GB28181 设备与通道都是**独立 20 位国标编码**（行政区划 6 + 行业 2 + 类型 3 + 序号），通道与设备的从属关系由 **Catalog 目录的 `ParentID`** 表达，**不存在 `channelId = deviceId + 后缀` 这种字符串前缀关系**。下发寻址（Request-URI/To/SDP/Subject）、回调解析、状态判定都按标准字段，不靠拼接/截断/前缀猜测。
- **不确定先查标准，不要猜**：拿不准某字段格式/某消息流程时，查 GB/T 28181 原文或框架（sip-gateway/gb28181）实现，禁止"感觉应该这样"就写死规则。
- **测试台（lab）的简化是例外，必须显式标注**：`wrapper/gb28181/lab/` 下为联调便利采用的非标约定（如模拟通道 `clientId + 两位序号`）**仅限 lab 自环**，注释必须写明"**非 GB28181 标准**"，且真相源单点收口（如 `LabChannelHolder.channelIdOf`/`ownsChannel`，生成与判定共用一处规则，禁止散落多份），非 lab 路径不得复用该约定。
- **`sip-common` 协议纯净性**：见 sip-proxy CLAUDE.md，`sip-common` 不得掺入业务逻辑。

### 架构迁移现状

已从「handler 分发」迁移到「command 主动发送 + 统一回调」。`wrapper/gb28181/` 下不再有 `*RequestHandler`/`*ResponseHandler`。

**出站指令（Command）**
- `client/command/`、`server/command/` 按业务域分包（`ptz`/`record`/`device`/`alarm`/`catalog`/`status`/`config`/`media`）
- 继承抽象基类统一设备获取、异常、日志与 `ResultDTO`：客户端 `AbstractVoglanderClientCommand`（走 `ClientCommandSender`），平台端 `AbstractVoglanderServerCommand`（走 `ServerCommandSender`）
- 设备信息由 `supplier/` 的 `VoglanderClientDeviceSupplier`/`VoglanderServerDeviceSupplier` 提供

**入站回调（统一入口）**
- `notifier/VoglanderBusinessNotifier` 是接入业务层的**唯一入口**，直接实现框架 `BusinessNotifier`（覆盖默认 `NoopBusinessNotifier`）
- **必须异步**：`notify(GatewayEvent)` 标注 `@Async("sipNotifierExecutor")`，否则设备超时重传；**不要**继承 `AbstractProtocolBusinessNotifier`——其 `notify()` 为 `final` 且内部自调用，`@Async` 代理失效
- 事件为三段式 `gb28181.Group.Name`，payload 为 `Map<String,Object>`，用 FastJSON2 反序列化；分发到 `DeviceRegisterService`/`DeviceManager`/`DeviceChannelManager`/`MediaSessionManager`

**会话状态（MediaSessionManager）**
- `MediaSessionManager` + `MediaSessionDO`(`tb_media_session`) 管理 INVITE 点播/回放会话，业务主键为 SIP `callId`
- 状态见 `MediaSessionConstant.Status`（ACTIVE=1/CLOSED=0/INVITING=2/FAILED=3），由 `Session.InviteOk/InviteFailure/Ack/Bye` 与 `Notify.MediaStatus` 事件驱动

**多节点 INVITE 上下文**
- `store/RedisInviteContextStore implements InviteContextStore`，`@ConditionalOnProperty(gateway.gb28181.store.type=redis)`，以 `sip:invite:ctx:{callId}` 存 `InviteContext`，支撑跨节点回包路由；单机默认走框架 `InMemoryInviteContextStore`

**启动与配置（易踩坑）**
- `ApplicationWeb` **必须** `@EnableSipServer`：它 `@Import` 了 `Gb28181CommonAutoConfig`(提供 `CommandStrategyFactory`)、`SipProxyServerAutoConfig`、`SipProxyAutoConfig`，这些无 `.imports` 注册不会自动激活；缺失则 `ServerCommandSender`/`ClientCommandSender` 无法实例化，且 `Gb28181GatewayAutoConfiguration`(`@ConditionalOnBean(ServerCommandSender)`) 会静默关闭事件管线
- `supplier/VoglanderDeviceSessionCache`（必需）：实现框架 `DeviceSessionCache`，委托 `VoglanderServerDeviceSupplier` 按 `deviceId` 提供 `ToDevice`，`ServerCommandSender` 构造依赖它
- `VoglanderServerDeviceSupplier`/`VoglanderClientDeviceSupplier` 标 `@Primary`，避免与框架默认 supplier 冲突 `NoUniqueBeanDefinitionException`
- `start/ServerStart`（CommandLineRunner）绑定 SIP 端口，**不可删除**（全工程唯一调用 `addListeningPoint` 处）；1.8.0 `SipLayer` 无 `setSipListener`，须用 `addListeningPoint(ip, port, sipListener, enableLog)`
- SIP 端配置见 `config/properties/` 的 `VoglanderSipServerProperties`/`VoglanderSipClientProperties`；`gateway:` 段见 `application-inte.yml`

**命令 API 迁移要点**
- `ServerCommandSender` 改为实例 Bean，按 `deviceId` 调用（如 `deviceInfoQuery(deviceId)`）；`ClientCommandSender` 仍 `@Component` + 静态方法
- 已移除：`PtzCmdEnum`/`PtzUtils`（改用 `PTZControlEnum` + `PTZInstructionBuilder`）、`ServerCommandSender.sendCommand("INFO",...)`、`deviceConfigDownloadQuery`、`Device.localIp`、`ClientCommandSender.sendCommand(...)`（改用实例 `send(CommandContext)`）

## ZLM 集成

- 后端 `/zlm/api/*` 代理到 ZLM；`VoglanderZlmHookServiceImpl` 处理回调（服务生命周期、流事件、节点心跳/状态）
- 配置 `zlm:`（`enable`/`hook-enable`/`servers[]`），`ZlmIntegrationConfig#getDefaultServer()` 取默认节点
- 流代理流程：前端 → `/zlm/api/proxy/add` → ZLM → Hook 回调 → 落库

## SSE 事件总线配置

Voglander 提供两种 SSE（Server-Sent Events）事件总线实现，通过 `sse.type` 属性选择：

### 实现类型

- **LocalSseEventBus** (`sse.type=local`)：单节点内存实现，不依赖 Redis
  - 适用：测试环境、单机部署、开发环境
  - 特点：轻量、无外部依赖、进程内事件分发
  - 启动日志：`SSE Event Bus: LocalSseEventBus (single-node) activated`

- **RedisBackedSseEventBus** (`sse.type=redis`)：基于 Redis Pub/Sub 的分布式实现
  - 适用：生产环境多节点部署
  - 特点：跨节点事件广播、支持水平扩展、15s 心跳保活
  - 依赖：需要 Redis 连接
  - 启动日志：`SSE Event Bus: RedisBackedSseEventBus (distributed) activated`

### 配置示例

**测试环境**（默认，`application-test.yml`）：
```yaml
sse:
  type: local  # 使用 LocalSseEventBus，无需 Redis
```

**生产环境**（多节点部署，`application.yml` 或 `application-prod.yml`）：
```yaml
sse:
  type: redis  # 使用 RedisBackedSseEventBus，需要配置 Redis

spring:
  data:
    redis:
      host: redis.example.com
      port: 6379
      password: your-password
```

**单机生产环境**（可选）：
```yaml
sse:
  type: local  # 单机部署也可使用 local 避免 Redis 依赖
```

### 配置规则

- **默认行为**：未配置 `sse.type` 时，默认使用 `local`（测试友好）
- **生产部署**：多节点部署**必须**显式配置 `sse.type=redis`
- **条件加载**：只有一个实现会被 Spring 加载，避免 bean 冲突
- **测试隔离**：测试环境默认 `local`，无需外部 Redis 服务

### Redis SSE 特定集成测试

日常用可控回调验证 SSE 顺序和断连。用户指定真实验收涉及 RedisBackedSseEventBus 行为时，使用 `@TestPropertySource` 覆盖配置：

```java
@SpringBootTest
@TestPropertySource(properties = "sse.type=redis")
class RedisBackedSseEventBusIntegrationTest extends BaseTest {
    @BeforeEach
    void checkRedisAvailable() {
        try (Jedis jedis = new Jedis("localhost", 6379)) {
            jedis.ping();
        } catch (Exception e) {
            Assumptions.assumeTrue(false, "Redis 不可用，跳过测试");
        }
    }
    // ... Redis SSE 特定测试
}
```

### 迁移说明（现有部署）

**如果您的生产环境已在使用 RedisBackedSseEventBus**：

1. 在部署新版本前，在配置文件中添加：
   ```yaml
   sse:
     type: redis
   ```

2. 验证启动日志确认 Redis 实现激活：
   ```
   SSE Event Bus: RedisBackedSseEventBus (distributed) activated, channel=sse:broadcast
   ```

3. 无需其他代码或数据迁移（SSE 是无状态的）

**说明**：旧配置项 `sse.redis.enabled` 已弃用，统一使用 `sse.type` 控制实现选择。

## 测试策略

默认以 MockMvc 等进程内入口调用候选，保留参数绑定、适用的鉴权、业务逻辑、异常映射和序列化。仅 Mock 数据和外部依赖。下表与基类说明供维护既有分层测试查阅。运行真实集成须有用户明确指定的范围，GitHub 必需检查按原流程保留。

| 层级 | 类型 | 注解 | 依赖 | 事务 | 基类 |
|------|------|------|------|------|------|
| Controller | 纯单元 | `@ExtendWith(MockitoExtension.class)` | `@Mock` + `@InjectMocks` | 无 | 无 |
| Service | 纯单元 | `@ExtendWith(MockitoExtension.class)` | `@Mock` + `@InjectMocks` | 无 | 无 |
| Manager | 集成 | `@SpringBootTest` + `BaseTest` | 真实 Bean | `@Transactional` | `BaseTest` |
| Manager (异步) | 集成 | `@SpringBootTest` + `BaseAsyncTest` | 真实 Bean | 无，手动清理 | `BaseAsyncTest` |
| Repository | 集成 | `@SpringBootTest` + `BaseTest` | 真实 DB | `@Transactional` | `BaseTest` |
| HTTP API（默认） | 进程内接口契约 | 按候选装配 | MockMvc 和 Mock 数据，保留业务与适用鉴权链 | 无，清理场景状态 | 无固定基类 |
| 已有 HTTP 集成 | 集成 | `@SpringBootTest` + 自定义基类 | `TestRestTemplate` | 无，手动清理 | 自定义 |
| 异步/Hook | 集成 | `@SpringBootTest` + `BaseAsyncTest` | 真实 Bean | 无，手动清理 | `BaseAsyncTest` |

### 测试基类使用指南

**BaseTest** (继承链: `BaseTest` → `@SpringBootTest(RANDOM_PORT)` + `@Transactional`)
- **适用**：同步 Manager/Repository 测试，单线程操作
- **特点**：`@Transactional` 自动回滚，无需手动清理
- **注意**：不适用于异步操作（`@Async`/`CountDownLatch`/并发）

**BaseAsyncTest** (继承链: `BaseAsyncTest` → `@SpringBootTest(RANDOM_PORT)` 无 `@Transactional`)
- **适用**：异步测试、并发测试、跨线程数据操作
- **特点**：无事务回滚，跨线程数据可见
- **必需**：在 `@AfterEach` 使用 `UniqueKeyFactory` + 手动清理
- **场景**：
  - 使用 `@Async` 方法的测试
  - 使用 `CountDownLatch` 的并发测试
  - 使用 `CompletableFuture` 的异步测试
  - 需要验证跨线程数据写入的测试

**BaseE2eTest**
- **适用**：端到端测试，SIP/GB28181 场景
- **特点**：RANDOM_PORT，包含完整应用上下文

### 集成测试与服务可用性

下例仅说明已有集成测试的依赖检测。默认契约测试不连接 Redis，选中方法跳过不能算通过。

**服务可用性检测模式**（使用 JUnit 5 Assumptions）：
```java
@BeforeEach
void checkRedisAvailable() {
    try (Jedis jedis = new Jedis("localhost", 6379)) {
        jedis.ping();
    } catch (Exception e) {
        Assumptions.assumeTrue(false, "Redis 不可用: " + e.getMessage());
    }
}
```

**集成测试执行**：
- 整套 `mvn test` 可能因依赖不可用跳过部分集成用例，不作为契约验收入口。
- 显式选择的集成测试必须执行，服务不可用时验收失败。V11 已发现开关未落实，须核实本轮 XML

### 测试隔离与并发

- **端口隔离**：所有 `@SpringBootTest` 使用 `RANDOM_PORT`，避免并发冲突
- **数据隔离**：使用 `UniqueKeyFactory` 生成唯一测试数据标识（时间戳 + 线程ID）
- **并行执行**：支持 `mvn test -DforkCount=2` 并行测试

### 详细文档

参阅[测试执行与排错](docs/development/testing/README.md#执行与排错)，包括 Maven 命令、异步测试清理、外部服务隔离和常见问题。

- **业务层（Controller/Service）禁用** `@SpringBootTest`/`@WebMvcTest`/`@MockitoBean`，纯 Mockito 单元测试
- 维护既有 Manager 集成测试时使用 `BaseTest` 或 `BaseAsyncTest`。用 `@Autowired` 注入 `IService<DO>`，用 `@MockitoBean` 替代外部集成，需要模拟 Assembler 时用 `thenAnswer` 做双向转换。用 `@BeforeEach/@AfterEach` 清理数据和缓存。
- **不要用 `@Transactional` 的场景**：跨线程/外部进程的数据操作、HTTP API、异步/`@Async`、Hook 回调、MQ、定时任务、WebSocket——这些事务无法回滚，且长事务易致 MySQL 锁等待；改用 `BaseAsyncTest` + 手动清理，并用唯一键（时间戳 + 线程索引）保证并发隔离

## 业务域速览

- **设备**：多协议摄像头（GB28181/ONVIF），状态在线(1)/离线(0) + 心跳，SIP 注册认证，单设备多通道
- **关键服务**：`DeviceRegisterService`(注册认证)、`DeviceCommandService`(PTZ/命令)、`MediaNodeService`(媒体节点)、`MediaSessionManager`(会话)、`BizTaskService`(持久化业务任务)
- 短时异步可复用现有受管执行器。持久化任务与技术调度按[内核分层](docs/architecture/overview.md#业务长任务内核分层)区分

## 配置文件

`application.yml`（主）/ `application-dev.yml`（开发）/ `application-test.yml`（测试）/ `application-repo.yml`（数据库）/ `application-inte.yml`（集成，含 SIP `gateway:` 段）
