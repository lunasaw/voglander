# 模块边界与业务运行规则

[开发规范入口](../development/README.md) · [运行架构与时序](overview.md) · [根构建](../../pom.xml)

以下以 `75f4d6ee` 为存量基线。规则约束新增及改动的行为。修复前先固定外部契约，保留错误响应、权限、事件、协议时序、数据库和配置兼容性。可见行为必须改变时，单列风险等待决策。各节门禁均为第三阶段设计，已有测试只在其原范围内提供证据。

## ARC-01 模块、调用与模型

**MUST** 按表选择代码归属。**MUST NOT** 把传递可见性视为任意调用授权。V35 的混淆来自把持久化接口 `IService<DO>` 与领域 Service 当成同一层。

### 编译期直接依赖矩阵

行依赖列，✓ 表示现有 POM 允许的项目内直接 compile 边，空位用 · 表示禁止自行添加。列为模块后缀缩写，R 为 repository，I 为 integration，T 为 test，P 为 coverage-report。外部库、父 POM 和运行时回调不在表内。

|模块|Common|Client|R|Manager|I|Service|Web|T|P|
|---|---|---|---|---|---|---|---|---|---|
|[voglander-common](../../voglander-common/pom.xml)|·|·|·|·|·|·|·|·|·|
|[voglander-client](../../voglander-client/pom.xml)|✓|·|·|·|·|·|·|·|·|
|[voglander-repository](../../voglander-repository/pom.xml)|✓|✓|·|·|·|·|·|·|·|
|[voglander-manager](../../voglander-manager/pom.xml)|·|·|✓|·|·|·|·|·|·|
|[voglander-integration](../../voglander-integration/pom.xml)|✓|✓|·|✓|·|·|·|·|·|
|[voglander-service](../../voglander-service/pom.xml)|✓|✓|·|✓|✓|·|·|·|·|
|[voglander-web](../../voglander-web/pom.xml)|·|·|·|·|✓|✓|·|·|·|
|[voglander-test](../../voglander-test/pom.xml)|·|·|·|·|·|·|✓|·|·|
|[voglander-coverage-report](../../voglander-coverage-report/pom.xml)|✓|✓|✓|✓|✓|✓|✓|·|·|

### 职责与扩展

包名相对 `io.github.lunasaw.voglander`。**SHOULD** 沿用相邻包，存量拼写如 `intergration` 不借治理静默重命名。链接只示范表中列出的职责。

|模块|允许代码、推荐包与扩展点|可暴露模型或产物|禁止职责|
|---|---|---|---|
|common|稳定常量、错误、注解，`common.enums` 的 [DeviceProtocolEnum](../../voglander-common/src/main/java/io/github/lunasaw/voglander/common/enums/DeviceProtocolEnum.java)|值类型、枚举、注解|领域处理器、数据库访问|
|client|跨模块契约，`client.domain.event`、`client.service.task` 的 [LongTaskHandler](../../voglander-client/src/main/java/io/github/lunasaw/voglander/client/service/task/LongTaskHandler.java)|[DeviceEvent](../../voglander-client/src/main/java/io/github/lunasaw/voglander/client/domain/event/DeviceEvent.java)、任务上下文和结果、SPI|具体 Handler、DO、应用编排|
|repository|表、条件 SQL、缓存及升级，`repository.entity/mapper` 的 [DeviceMapper](../../voglander-repository/src/main/java/io/github/lunasaw/voglander/repository/mapper/DeviceMapper.java)|仅持久化边界内的 DO、投影及受限操作|HTTP、流程、第三方业务调用|
|manager|事务内协调、装配、分片、亲和路由，`manager.manager/assembler/event/routing` 的 [DeviceAssembler](../../voglander-manager/src/main/java/io/github/lunasaw/voglander/manager/assembler/DeviceAssembler.java)|DTO、查询条件对象、事件接口|向业务调用者公开 DO 或 Wrapper、反向依赖领域 Service|
|integration|SDK 适配、回调翻译，`intergration.wrapper` 的 [VoglanderBusinessNotifier](../../voglander-integration/src/main/java/io/github/lunasaw/voglander/intergration/wrapper/gb28181/notifier/VoglanderBusinessNotifier.java)|适配结果、协议事件，SDK 类型限适配边界|决定 HTTP 响应、持有业务配额、直接写库|
|service|跨 Manager 和外部动作编排，`service.live.protocol`、`service.task` 的 [BizTaskWorker](../../voglander-service/src/main/java/io/github/lunasaw/voglander/service/task/BizTaskWorker.java)|业务 DTO、任务结果、领域接口|Mapper、DDL、直接操作 DO|
|web|启动装配、认证、校验、协议转换，`web.api.<领域>.assembler` 的 [DeviceWebAssembler](../../voglander-web/src/main/java/io/github/lunasaw/voglander/web/api/device/assembler/DeviceWebAssembler.java)|Req、VO、既有 AjaxResult 或专用事件、文件和流|SQL、跨表事务、维护设备事实|
|test|[构建配置](../../voglander-test/pom.xml) 中的 Web 依赖及测试插件，保留构建用途|构建产物，无生产接口|业务实现、新增测试源。测试统一放 Web 的 `src/test/java/io/github/lunasaw/voglander`|
|coverage-report|[JaCoCo 汇总配置](../../voglander-coverage-report/pom.xml)，无业务包|覆盖率报告|业务 Bean、被生产模块反向引用、代替实跑清单|

### 运行时调用链

- 简单 CRUD **MAY** 由 Web 直接调 Manager DTO 入口，例见 [DeviceController](../../voglander-web/src/main/java/io/github/lunasaw/voglander/web/api/device/DeviceController.java) 的 `getDeviceDTOById` 调用。Manager 经既有持久化服务或仓储完成操作。Web 通过 Service 传递可见 Manager，不因此新增 POM 边。单表也禁止从 Web、领域 Service 直调 [DeviceService](../../voglander-manager/src/main/java/io/github/lunasaw/voglander/manager/service/DeviceService.java) 这类继承 `IService<DeviceDO>` 的接口，即使它位于 Manager 模块。
- 复杂业务从 Web 进入领域 Service，再调用多个 Manager 和适配器。单个一致性边界内的多表写交给 Manager。实时媒体走 MEDIA-01，持久长任务走 ASYNC-01，外部回调走 SPI-01。
- 反例为 V22 将实体与 Wrapper 带到设备分页入口、V23 在 Controller 筛选跨表事实。存量先锁定分页及排序、空值、错误和权限，再把条件移到内部。V61 仅准报告模块聚合全部生产模块，V48 的历史测试位置不扩散。

### 数据模型流转

```mermaid
flowchart LR
    A[Web Req] -->|WebAssembler| B[DTO 或 QO]
    B -->|简单请求| C[Manager]
    B -->|复杂请求| D[领域 Service]
    D --> C
    C -->|Assembler| E[DO 与内部条件]
    E --> F[Repository]
    F -->|DO 或投影| G[Manager 装配 DTO]
    G -->|可经领域 Service| H[WebAssembler]
    H --> I[既有 VO 或协议响应]
```

事件载荷按契约转换，不把 SDK 可变实体或 DO 透传给 SSE。模型流向不代表编译依赖。

**门禁**　PR 改 POM 时解析各 profile 有效直接边，与矩阵对照。改 Java 时按引用类型、继承链和公开泛型检查新增越层，沿用 [TaskContractDependencyArchitectureTest](../../voglander-web/src/test/java/io/github/lunasaw/voglander/architecture/TaskContractDependencyArchitectureTest.java) 的契约隔离思路，原测试不覆盖全仓。失败报 `ARC-01 调用方→目标类型越层，请改用 Manager DTO 入口或下沉持久化`。用 V22 验证拒绝，简单查询与 V61 验证放行，旧违规只按具体符号登记。

## SVC-01 领域服务与状态推进

**MUST** 在涉及多个独立业务动作、远端调用或失败补偿时由领域 Service 持有流程。先校验授权与当前状态，确定业务幂等键和允许的迁移，再经 Manager 条件写入。外部 I/O 脱离写事务，结果按对象、执行代次及预期状态提交。更新零行时回读，区分重复完成、已取消和并发冲突。失败保留可恢复事实，补偿本身可重入。

**SHOULD** 在多实现、SPI、跨模块稳定契约处提取接口，单实现内部算法可用具体类。**MUST NOT** 为满足层数复制相同签名的转发链，或让 Controller 承担补偿。例外为保持兼容的既有门面，需有调用者和契约回归。

**依据与例子**　[BizTaskWorker](../../voglander-service/src/main/java/io/github/lunasaw/voglander/service/task/BizTaskWorker.java) 的处理器调用与 [BizTaskCompletionManager](../../voglander-manager/src/main/java/io/github/lunasaw/voglander/manager/manager/BizTaskCompletionManager.java) 的 `completeSuccess/completeFailure` 分离，可复用完成职责划分。同数据源、幂等的完成参与者可在完成事务内写领域结果，禁止把网络请求放入参与者。V09 的取消直接更新任务事实、V08 把配置成功等同动作成功均应拆开。存量先记录运行中执行保护与部分成功的原响应。

**门禁**　PR 静态检查 Service 对 Mapper、JDBC、持久化服务的新调用，人工审查流程边界。涉及状态改动时注入重复提交、竞争取消、远端成功后本地失败，验证只推进一次、失败可追踪、逐任务隔离。报 `SVC-01 状态写入绕过条件或补偿，请经 Manager 条件更新并回读`。原 V08、V09 不作新增豁免。

## SPI-01 协议扩展、事件和回调

**MUST** 先确定方向，再选择现有接口。下列箭头均为运行时调用。

|入口|处理链与依据|验收|
|---|---|---|
|GB28181/SIP 入站|Notifier → [ShardDispatcher](../../voglander-manager/src/main/java/io/github/lunasaw/voglander/manager/event/ShardDispatcher.java) → [EventShard](../../voglander-manager/src/main/java/io/github/lunasaw/voglander/manager/event/EventShard.java) → [InboundEventDispatcher](../../voglander-manager/src/main/java/io/github/lunasaw/voglander/manager/event/InboundEventDispatcher.java) 按事件 protocol 查找 Manager 的 [ProtocolEventHandler](../../voglander-manager/src/main/java/io/github/lunasaw/voglander/manager/event/ProtocolEventHandler.java) → Integration 的 [Gb28181ProtocolHandler](../../voglander-integration/src/main/java/io/github/lunasaw/voglander/intergration/wrapper/gb28181/handler/Gb28181ProtocolHandler.java) → Manager 状态入口|注册、心跳、目录和告警按键有序，缺协议或未知协议保持现有处理，重复注册检测|
|平台下发|[DeviceAgreementService](../../voglander-service/src/main/java/io/github/lunasaw/voglander/service/command/DeviceAgreementService.java) 的 `getCommandService` → Client 的 [DeviceCommandService](../../voglander-client/src/main/java/io/github/lunasaw/voglander/client/service/device/DeviceCommandService.java) → Service 的 [GbDeviceCommandService](../../voglander-service/src/main/java/io/github/lunasaw/voglander/service/command/impl/GbDeviceCommandService.java) → Integration SDK 包装|已注册类型正确分发，未知类型与不支持能力保持拒绝语义|
|媒体|[MediaProtocolRouter](../../voglander-service/src/main/java/io/github/lunasaw/voglander/service/live/protocol/MediaProtocolRouter.java) 的 `resolveForDevice` → Service 的 [MediaProtocolHandler](../../voglander-service/src/main/java/io/github/lunasaw/voglander/service/live/protocol/MediaProtocolHandler.java) → [Gb28181MediaProtocolHandler](../../voglander-service/src/main/java/io/github/lunasaw/voglander/service/live/protocol/impl/Gb28181MediaProtocolHandler.java) 的 `establish/terminate` → SIP、ZLM 适配器|构造器对同协议多实现报错，测试未注册、重复及多协议单实现|

Manager 只依赖自己的入站接口，由 Spring 注入实现。Integration 可在既有回调中调用 Manager 的状态操作，复杂跨域后续动作经明确事件契约交付。**MUST NOT** 让 Manager 导入 Integration 实现或让适配器反向引用上层 Service。V46 单批 SSE 回放走独立读取接口，不能改成长连接。实时事件 SSE 经 [SseEventBus](../../voglander-service/src/main/java/io/github/lunasaw/voglander/service/sse/SseEventBus.java) 按现有实现发布，保留事件名称、载荷和节点语义。

**MUST** 依据权威协议类型、资产关联和能力判断 ONVIF、GB28181 归属，单笔与批量共用判断。沿用 ResultDTO 的 Wrapper 复用 WrapperExceptionHandler 的通用校验，业务专用校验交同域 Validator，脱敏记录操作开始、成功或失败。SDK 错误在适配边界转换，席位与配额归领域，HTTP 映射归 Web。**MUST NOT** 按设备号前缀、具体类或实验编号替代路由。SIP 会话以 callId 为核心，使用 [MediaSessionManager](../../voglander-manager/src/main/java/io/github/lunasaw/voglander/manager/manager/MediaSessionManager.java) 的 `onInviteOk/onInviteFailure/onAck`，按既有 BYE、MediaStatus 实参关联，禁止把设备标识误作 callId。级联注册由领域维护对端代次并拒绝迟到回调。

**存量与门禁**　V21 前缀、V30 类型分支、V32 职责混合、V52 入口状态按方法登记。保留当前回放支持范围，禁止因抽取 SPI 新增协议能力。V60 实验推流仅限原显式开关和隔离环境。PR 扫描新增具体实现判断和反向依赖，前缀命中需人工辨别用途。以同前缀不同协议、无关联、重复回调及迟到 ACK 验证上表。报 `SPI-01 协议分派绕过注册表，请使用权威关联与对应 SPI`。

## MEDIA-01 设备、推拉流与会话生命周期

**MUST** 将期望配置、本地执行记录和远端实际状态分别回读。以下为应验证的行为，存量未满足的分支先固定原协议。

|阶段|执行与检查|
|---|---|
|注册、续期、注销、离线|验证设备归属和事件代次。仅在 `voglander.command.affinity-route.enabled=true` 时按 [DeviceNodeRouteService](../../voglander-manager/src/main/java/io/github/lunasaw/voglander/manager/routing/DeviceNodeRouteService.java) 的注册、续期、查找和清理入口维护亲和性，结合 [DeviceManager](../../voglander-manager/src/main/java/io/github/lunasaw/voglander/manager/manager/DeviceManager.java) 的 `patchLiveness` 和 [DeviceChannelManager](../../voglander-manager/src/main/java/io/github/lunasaw/voglander/manager/manager/DeviceChannelManager.java) 的 `cascadeOffline` 校验设备、通道、会话与路由。迟到离线不得清除新注册，现有 `clear` 仅按设备键删除，不能单独提供代次保护。|
|直播首播与复用|参考 [MediaPlayServiceImpl](../../voglander-service/src/main/java/io/github/lunasaw/voglander/service/live/impl/MediaPlayServiceImpl.java) 的 `establish` 选点与协议分派。复用前核对流、节点、会话及模式，区域准入约束优先，普通请求沿现有节点选择器。区分本次新建和共享引用，跟踪占位记录、真实 callId、RTP、Hook 就绪和缓存发布。|
|超时、失败、退出|从申请到发布全程补偿。仅释放本次取得的资源，校验会话代次与节点后终止、回收端口、释放准入和清理记录。共享流只撤销本次引用，保留直播宽限与回放停止差异。参考 `closeAfterOfflineProbe` 的再校验，禁止拿旧探测结果关闭新流。|
|推拉流启停、单删和批删|按目标记录配置、远端动作、回读和部分失败。区分确认停止、确认不存在和结果未知。删除前检查活动引用与远端资源，未知结果保留追踪和补偿。若新拒绝、停流或反馈改变既有可见行为，先提交独立决策。|

**MUST NOT** 把本地配置更新当成远端成功，或无条件清理共享资源。V07、V08 保留旧响应快照，V12 覆盖就绪后写缓存失败，V13 在线批删语义待确认，不预设产品策略。V25 空同步不能作为在线事实证据。

**门禁**　触及上述路径的 PR 运行隔离节点与适配器故障测试，覆盖并发首播、迟到 Hook、缓存失败、停流超时、部分删除、重复释放、节点退出，核对外部响应、远端流、端口、引用计数和库缓存一致性。报 `MEDIA-01 会话或资源未收敛，请按节点与会话代次回读并补偿`。静态分析不能单独判定通过。

## ASYNC-01 并发、分片、调度与长任务

- **MUST** 完整构造共享对象后通过同步、不可变快照或等效机制安全发布，懒加载和主动替换使用同一协调方式。V10 先发布后填值为反例。V42 仅为疑似，先在慢信令下测音频节拍、锁等待与迟到应答，禁止凭锁的存在直接拆锁。
- **MUST** 为异步工作指定线程池归属、队列与并发上限、超时、拒绝处理和清理责任。参考 [ImageThumbnailService](../../voglander-service/src/main/java/io/github/lunasaw/voglander/service/image/ImageThumbnailService.java) 构造器的有界队列和拒绝策略，`close` 发出强制停机请求，不能证明线程已退出。中断后取消下游、释放本次资源并传播中断或恢复标志，禁止 V31 吞中断后继续重试。仅幂等操作可在总时限及次数内退避重试。
- **MUST** 沿用 `ShardDispatcher.getShardIndex` 的 deviceId、缺失时 correlationId、再缺失时 type 顺序。保持同键已接收事件 FIFO，禁止消费后再无序并发投递。冗余 Keepalive 满队可按既有策略丢弃并计数。关键事件的限时 offer 可能失败，禁止假定已投递。停机先停止接收，核对已接收事件处理结果或可恢复去向，在依赖销毁前限时等待并核实线程退出。
- **MUST** 对需要持久化、取消和恢复的业务执行复用内部创建 API、LongTaskHandler、[BizTaskDispatcher](../../voglander-service/src/main/java/io/github/lunasaw/voglander/service/task/BizTaskDispatcher.java)、Worker 和完成 Manager。禁止公开任意 taskType 与 payload 直通入口。核对租约、执行身份、取消和重试上限，迟到结果不能覆盖新执行。技术心跳、会话回收等使用 [TechnicalScheduler](../../voglander-common/src/main/java/io/github/lunasaw/voglander/common/anno/TechnicalScheduler.java)，独立于业务任务开关。短时本地缩略图计算可保留受控专用池，无需入业务任务表。

**门禁**　PR 复用 [TechnicalSchedulerArchitectureTest](../../voglander-web/src/test/java/io/github/lunasaw/voglander/architecture/TechnicalSchedulerArchitectureTest.java) 核对调度归属，扫描新增裸线程、无界池及中断捕获后人工复核。选跑 [ShardDispatcherFifoTest](../../voglander-web/src/test/java/io/github/lunasaw/voglander/manager/event/ShardDispatcherFifoTest.java) 相关场景，补并发读写、满队、租约失效、停机、中断和重复取消探针。以屏障和限时等待断言结果、线程退出及资源归还，禁止 V33 恒真断言。V09、V10、V31、V33 按受影响方法治理，V42 保留待验证。报 `ASYNC-01 顺序、取消或退出证据缺失，请恢复分片或任务入口并断言实际终态`。
