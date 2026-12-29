# Voglander 第一阶段视觉插件 Runtime 与 LiteFlow 编排设计

日期：2026-12-29
状态：设计方案已写入，接口契约、LiteFlow 依赖版本和实时 Python runner 接线待冻结
适用仓库：voglander
相关能力：业务长任务、视觉插件注册、图像资产、ZLMediaKit 截图、Python 视觉运行时

## 0. 方案结论

第一阶段引入 LiteFlow 作为 Voglander 进程内的图执行引擎。Voglander 自己保留任务租约、设备和通道授权、插件版本固定、图像资产生命周期、状态去重、事件 outbox 和权限控制。任务租约以数据库为权威来源，CacheService 和 BlobStore 都通过可替换 provider 提供能力，Redis 不作为第一阶段强依赖。

LiteFlow 只负责执行已经发布的节点图。它不成为插件协议、任务事实或编排配置的权威来源。编排配置使用 Voglander 自己的规范化 JSON 保存，发布时生成不可变版本和 SHA-256，运行时编译成 LiteFlow chain。这样可以先得到成熟的串行、条件、并行和异常传播能力，也能为后续视图层编排保留稳定模型。

第一期数据面使用一条持续运行链：

~~~text
ZLM getSnap
→ 图像资产存储
→ YOLO 人形检测
→ 通用事件上报
~~~

zlm.getSnap 是图中的普通节点。每 5 秒由任务 Runtime 创建一个新的 frame slot 执行一次链。任务本身绑定一个设备和一个通道，并绑定一个已经发布的编排版本。

第一阶段复用已有业务长任务内核，以一个持续执行的 VISION_PIPELINE 任务承载一个机位的生命周期。核心任务表只保存一个活动执行，frame 结果使用图像资产、运行状态和事件 outbox 表达，避免每个 5 秒采样点都制造完整的业务任务执行记录。

## 1. 当前基线与缺口

### 1.1 已存在的可复用能力

| 能力 | 当前入口 | 本方案的用法 |
| --- | --- | --- |
| 业务长任务 | LongTaskHandler、BizTaskWorker、BizTaskLeaseRecovery | 承载视觉 pipeline 的创建、领取、租约、重试、取消和恢复 |
| 任务事实 | tb_biz_task、tb_biz_task_execution、tb_biz_task_event | 保存用户任务和持续执行的生命周期 |
| 图像资产 | ImageStorageService、ImageAssetDO、ImageAssetSourceDO | 保存 ZLM 截图、生成受控访问引用和执行 TTL 清理 |
| ZLM 截图 | ZlmMediaSnapshotAdapter、MediaSnapshotAdapter | 调用 ZLM getSnap，检查临时文件和默认占位图 |
| Python 制品 | VisionPluginRegistry、plugins/vision-runtime | 校验、发布和绑定 Python 插件包 |
| 插件事件 | VisionPluginEventCore、tb_vision_plugin_event* | 事件去重、顺序游标、持久 outbox 和查询 |
| 设备目录 | DeviceManager、DeviceChannelManager | 校验设备和通道权限，解析模拟设备与真实设备的媒体事实 |
| 模拟设备 | 现有外部模拟设备和默认素材 | 第一阶段的 Voglander 调试来源，保留在模拟设备侧 |

### 1.2 当前缺口

- 没有统一的图编排版本模型和 LiteFlow 编译器。
- VisionPluginTaskPlanning 目前只保存单插件候选计划，不能表示多节点图。
- Python runner 目前以隔离离线自检为主，还没有接受实时图像资产引用的持续执行通道。
- 没有按任务和节点保存 hasPerson 这类状态，也没有状态变化事件的原子去重。
- 图像资产已有存储抽象，但还没有 VISION_FRAME 的最新帧指针和事件证据升级规则。
- 现有合成视觉任务 SYNTHETIC_VISION 继续服务演练用途。本方案新增 VISION_PIPELINE，不修改旧任务的外部行为。

## 2. 目标、非目标与约束

### 2.1 第一阶段目标

1. 引入 LiteFlow 依赖和 Voglander 编排编译器。
2. 保存可供未来视图层编辑的规范化编排图、草稿、发布版本和版本摘要。
3. 创建绑定设备、通道和编排发布版本的 VISION_PIPELINE 任务。
4. 以 5 秒间隔执行 zlm.getSnap → image.asset.store → yolo.person → event.reporter。
5. 通过现有图像资产存储保存截图，并以 imageAssetRef 和受控读取能力供 YOLO 使用。
6. 通过现有 Python 视觉运行时执行 YOLO，不把 Python 代码装进 Voglander JVM。
7. 仅在状态发生 无人 → 有人 或 有人 → 无人 时产生事件。
8. 状态变化关联的图像资产长期保留，其他处理帧按 TTL 自动清理，只保留最近帧作为任务当前画面。
9. 任务重启、worker 失租和重复提交时，事件不重复产生，旧执行不能覆盖新执行。
10. 保持现有鉴权、设备权限、任务权限和敏感信息保护规则。

### 2.2 非目标

- 第一阶段不实现视图层拖拽画布和前端页面。编排 JSON 和后端 API 先成为前端的稳定输入。
- 第一阶段不引入 Temporal、Conductor 或 NiFi 作为整个视觉任务控制面。
- 第一阶段不使用 LiteFlow 的 Jython Python 引擎。YOLO 继续使用隔离的 Python runtime。
- 第一阶段不执行任意上传的 Java JAR。Java 节点先使用平台受信的内置实现，外部 Java 包沿用同一 PluginExecutor 契约，待独立的 Java 包加载和安全评审完成后接入。
- 第一阶段只支持一个图像输入、一个设备通道和串行链路。并行、循环、人工审批和多媒体输入保留在图模型中，编译器按能力逐步开放。
- 第一阶段不向公网暴露 ZLM URL、插件 worker URL、文件绝对路径或访问密钥。
- 第一阶段不替换 /api/v1/synthetic-vision/*、现有图像资产 API 或现有插件注册 API。

### 2.3 约束

- 所有 Java 代码使用 Java 17 和 jakarta.*，分层遵循 Voglander 现有模块边界。
- HTTP JSON 契约先在 Apifox 冻结。本文的 API 仅为设计草案。
- 插件代码和制品摘要必须来自受信注册和发布记录。任务创建时固定插件版本、bundle SHA 和编排 release SHA。
- 插件只能通过运行时能力访问截图、图像资产、任务状态和事件 outbox。插件不能直接访问数据库、Redis、ZLM secret 或宿主文件系统。
- 运行时副作用采用至少一次执行语义。状态 CAS、事件唯一键和 outbox 事务提供业务幂等。
- CacheService 统一抽象短期缓存，第一阶段默认 LocalCacheProvider，RedisCacheProvider 通过配置启用。缓存不能承担任务锁和租约权威。
- BlobStore 统一抽象截图二进制，第一阶段默认本地文件 provider，后续可以切换到 MinIO、S3 或其他对象存储。
- SQLite 只支持单 Runtime 单节点运行。多 Worker 部署需要共享的 MySQL 或 PostgreSQL，并使用数据库租约和 fencing token 防止旧 Worker 写入。
- Python Worker 第一阶段与 Runtime 同机，通过 AssetReadClient 读取 imageAssetRef。Worker 长驻运行，模型按插件实例加载，不按每帧启动进程。
- Runtime 必须限制 CPU、GPU、任务数、单任务并发、单帧时长和图像尺寸。第一阶段 Java 插件只允许平台内置或签名制品。

## 3. 方案选择

### 3.1 方案比较

| 方案 | 适合内容 | 主要成本 | 结论 |
| --- | --- | --- | --- |
| Voglander 自建串行执行器 | 先跑通四个节点和 5 秒循环 | 条件、并行、异常传播和后续画布语义需要重复建设 | 作为节点协议和领域能力保留，不作为唯一图执行器 |
| LiteFlow 嵌入 Spring Boot | 进程内节点图、条件、并行、循环、动态 chain 和异常传播 | Java 侧需要适配 Python executor，任务租约和资产语义仍由 Voglander 负责 | 选用 |
| Temporal 或 Conductor | 跨服务持久工作流、任务队列和长时间恢复 | 需要额外服务和存储。每个 5 秒 frame 进入历史会制造很高的 workflow 事件量 | 第一阶段保留调研结论，后续按规模评估 |
| Apache NiFi | 图形化数据流、背压、路由和 provenance | 运维形态和数据流语义较重，插件任务权限和设备租约仍需另建 | 第一阶段不引入 |

LiteFlow 的官方文档说明了串行、条件、并行、循环和动态 chain 能力，见 [LiteFlow 组件编排文档](https://liteflow.cc/pages/5816c5/)。LiteFlow 的 Python 支持基于 Jython，见 [LiteFlow Python 脚本引擎文档](https://liteflow.cc/pages/114982/)。YOLO 运行路径保留 Voglander 现有 Python runner，从而使用平台自己的制品校验、依赖锁、资源限制和进程边界。

### 3.2 设计原则

~~~text
规范化图 JSON
   ↓ 发布校验、schema 校验、端口校验、SHA-256
不可变 Orchestration Release
   ↓ OrchestrationCompiler
LiteFlow Chain
   ↓ 每个 frame 新建 slot
Node Adapter
   ↓
Voglander 能力端口 / Java 内置插件 / Python Plugin Executor
~~~

下一次更换执行引擎时，只替换 OrchestrationCompiler 和 GraphExecutionEngine。任务、插件 manifest、资产、状态和事件契约保持稳定。

## 4. 总体架构

~~~mermaid
flowchart TB
    subgraph Control[控制面]
        OC[VisionOrchestrationController]
        OAS[VisionOrchestrationApplicationService]
        VALIDATOR[OrchestrationValidator]
        COMPILER[OrchestrationCompiler]
        RELEASE[(tb_vision_orchestration_revision)]
        CONTRACT[(tb_vision_plugin_contract)]
        OC --> OAS --> VALIDATOR --> COMPILER
        COMPILER --> RELEASE
        VALIDATOR --> CONTRACT
    end

    subgraph Task[任务面]
        TC[VisionPipelineTaskController]
        TAS[VisionPipelineTaskApplicationService]
        BIZ[(tb_biz_task / tb_biz_task_execution)]
        PIPE[(tb_vision_pipeline_task)]
        TC --> TAS --> BIZ
        TAS --> PIPE
        TAS --> RELEASE
    end

    subgraph Runtime[执行面]
        WORKER[BizTaskWorker]
        HANDLER[VisionPipelineTaskHandler]
        FLOW[LiteFlow GraphExecutionEngine]
        NODES[Node Adapters]
        PY[PythonRuntimeSupervisor]
        WORKER --> HANDLER --> FLOW --> NODES
        NODES --> PY
    end

    subgraph Platform[平台能力]
        DEVICE[Device / Channel Manager]
        ZLM[MediaSnapshotAdapter / ZLM getSnap]
        ASSET[Image Asset Service]
        STATE[(tb_vision_pipeline_state)]
        CHECKPOINT[(tb_vision_pipeline_checkpoint)]
        EVENTS[(tb_vision_plugin_event + outbox)]
        DEVICE --> ZLM
        NODES --> DEVICE
        NODES --> ZLM
        NODES --> ASSET
        NODES --> STATE
        NODES --> CHECKPOINT
        NODES --> EVENTS
    end

    BIZ --> WORKER
    PIPE --> HANDLER
    RELEASE --> HANDLER
    CONTRACT --> HANDLER
~~~

### 4.1 运行时责任分界

| 能力 | 责任归属 | LiteFlow 是否负责 |
| --- | --- | --- |
| 节点顺序、分支和节点异常传播 | LiteFlow chain | 是 |
| 编排草稿、发布版本、图 SHA | Voglander | 否 |
| 设备和通道权限 | Voglander | 否 |
| 5 秒触发、任务租约、取消、重试 | BizTaskWorker 和 LongTaskHandler | 否 |
| ZLM 截图和媒体租约 | Voglander integration | 否 |
| Python 进程、制品和资源隔离 | Python runtime supervisor | 否 |
| 图像资产和访问引用 | 图像领域服务 | 否 |
| hasPerson 状态和变化判断 | event.reporter + state store | 否 |
| 事件持久化、outbox、SSE | Voglander | 否 |

### 4.2 Provider 与部署边界

- 插件通过 `CacheService` 访问短期 JSON 结果和临时状态。`LocalCacheProvider` 是第一阶段默认实现，`RedisCacheProvider` 作为可配置实现。插件不能感知具体 provider，也不能把缓存当作任务锁。
- 插件通过 `BlobStore` 访问截图二进制。第一阶段使用本地文件实现，接口保留切换 MinIO、S3 或其他对象存储的能力。
- 任务租约、fencing token 和任务状态以数据库为权威来源。SQLite 运行形态限定为单 Runtime 单节点。多 Worker 部署需要共享 MySQL 或 PostgreSQL，缓存不能替代数据库租约。
- Python Worker 第一阶段与 Runtime 同机，由 `PythonRuntimeSupervisor` 管理长驻进程。Worker 使用 `AssetReadClient` 按 imageAssetRef 读取 READY 资产，不能接触宿主绝对路径、Redis 连接信息或存储密钥。
- 模型按插件实例在 Worker 生命周期内加载并复用。Runtime 对 CPU、GPU、任务总数、单任务并发、单帧超时和图像尺寸设置硬限制。

## 5. 模块划分

### 5.1 Maven 模块落位

| 模块 | 新增或扩展内容 | 对外暴露 |
| --- | --- | --- |
| voglander-common | VISION_PIPELINE、插件执行类型、节点状态、帧状态、事件变化类型、稳定错误码和配置键 | 枚举、常量、值对象 |
| voglander-client | VisionNodeExecutor、VisionRuntimeCapability、CacheService、BlobStore、AssetReadClient、ImageAccessGrant、VisionEventSink、编排 release 和任务命令 DTO | 与领域无关的 Java SPI |
| voglander-repository | 编排 revision、插件 contract、pipeline task、pipeline state、pipeline checkpoint 的 DO/Mapper。复用图像资产和插件事件 store | 仅 DO、Mapper 和受限查询 |
| voglander-manager | 编排、任务绑定、状态 CAS、事件证据保留请求和权限范围 Manager | DTO、事务内条件写入 |
| voglander-integration | ZLM getSnap、对象存储和现有媒体路由适配。保留现有 intergration 包名约定 | 协议适配结果 |
| voglander-service | LiteFlow starter、编排校验和编译、节点适配器、VisionPipelineTaskHandler、Python runtime supervisor、事件 reporter | 领域服务和 LongTaskHandler |
| voglander-web | 编排草稿/发布和 pipeline task 控制 API、权限、Req/VO、Apifox 契约测试 | HTTP API |
| plugins/vision-runtime | manifest、job、event schema，实时 worker transport 和 Python 插件包模板 | Python worker 进程 |

### 5.2 推荐包结构

~~~text
voglander-service/src/main/java/.../service/vision/runtime/
├── VisionPipelineTaskHandler.java
├── VisionPipelineSession.java
├── VisionFrameLoop.java
├── GraphExecutionEngine.java
├── OrchestrationCompiler.java
├── LiteFlowGraphExecutionEngine.java
├── VisionNodeExecutionContext.java
├── VisionNodeResult.java
├── capability/
│   ├── SnapshotCapability.java
│   ├── ImageAssetCapability.java
│   ├── ImageAccessCapability.java
│   ├── RuntimeStateCapability.java
│   └── EventReportCapability.java
├── node/
│   ├── VisionLiteFlowNode.java
│   ├── ZlmGetSnapNode.java
│   ├── ImageAssetStoreNode.java
│   ├── YoloPersonNode.java
│   └── EventReporterNode.java
└── python/
    ├── PythonRuntimeSupervisor.java
    ├── PythonPluginExecutor.java
    └── PythonWorkerTransport.java

voglander-service/src/main/java/.../service/vision/orchestration/
├── VisionOrchestrationApplicationService.java
├── OrchestrationValidator.java
├── OrchestrationReleaseService.java
├── PluginContractResolver.java
└── CanonicalJsonHasher.java
~~~

LiteFlow 类型和 API 只出现在 LiteFlowGraphExecutionEngine、VisionLiteFlowNode 和 Spring 配置中。插件 manifest、节点结果和能力端口不引用 LiteFlow 类型，插件包也不需要知道 LiteFlow 的存在。

## 6. 编排模型

### 6.1 草稿、发布版本和执行计划

编排的权威数据由 Voglander 保存。

| 对象 | 作用 | 可变性 |
| --- | --- | --- |
| Orchestration | 名称、所有者、当前草稿和发布指针 | 名称和草稿指针可变 |
| OrchestrationRevision | 一次草稿或发布快照 | 草稿可变，发布后不可变 |
| CompiledExecutionPlan | 端口检查后的执行计划、节点绑定和 chain ID | 与 release 一起不可变 |
| PluginContract | 由受信 manifest 投影出的端口和 schema | 插件版本不可覆盖 |

发布流程如下：

~~~text
草稿 JSON
→ 解析并规范化 JSON
→ 节点存在性、插件实例和版本状态校验
→ 模型资产存在性、摘要和运行 profile 校验
→ 输入输出端口兼容性校验
→ 节点 configSchema 和 event schema 校验
→ 图无环、入口和出口校验
→ 生成 LiteFlow compiled plan
→ 计算 graphSha256 与 planSha256
→ 原子写入 PUBLISHED revision
~~~

任务只允许引用 PUBLISHED revision。任务创建时再次检查 revision、插件实例、模型资产和运行 profile 状态，并把 release id、graph SHA、plan SHA、所有插件 bundle SHA 和模型资产摘要固化到任务快照。发布后修改草稿会生成新 revision，不会影响现有任务。已发布 revision 引用的插件版本不能删除，只能标记为废弃。废弃版本继续服务已有任务，新编排不能再引用。

### 6.2 规范化图 JSON

以下 JSON 表示第一阶段的基础链路。字段名称是设计草案，正式版本需要进入 JSON Schema 和 Apifox 评审。

~~~json
{
  "apiVersion": "voglander.vision.orchestration.v1",
  "id": "orch_person_presence",
  "revision": 3,
  "displayName": "人员出现检测",
  "entryNode": "snap",
  "exitNodes": ["report"],
  "nodes": [
    {
      "id": "snap",
      "plugin": {"id": "builtin.zlm.get-snap", "version": "1.0.0"},
      "kind": "SOURCE",
      "config": {"snapshotTimeoutSeconds": 15}
    },
    {
      "id": "asset",
      "plugin": {"id": "builtin.image.asset.store", "version": "1.0.0"},
      "kind": "TRANSFORM",
      "config": {"retention": "TTL"}
    },
    {
      "id": "person",
      "plugin": {"id": "lunasaw.yolo-person", "version": "1.0.0", "profile": "py311-cpu"},
      "kind": "DETECTOR",
      "config": {"confidenceMin": 0.65}
    },
    {
      "id": "report",
      "plugin": {"id": "builtin.event.reporter", "version": "1.0.0"},
      "kind": "SINK",
      "config": {
        "eventType": "voglander.person.presence.changed.v1",
        "displayName": "人员状态变化",
        "state": {"path": "/hasPerson", "type": "boolean", "baseline": "SILENT"},
        "values": {
          "true": {"code": "PERSON_PRESENT", "label": "有人"},
          "false": {"code": "PERSON_ABSENT", "label": "无人"}
        },
        "evidence": {"assetPath": "/imageAssetRef", "retention": "EVENT_EVIDENCE"},
        "sink": {"protocol": "PLATFORM_OUTBOX"}
      }
    }
  ],
  "edges": [
    {"from": "snap", "to": "asset", "fromPort": "frame", "toPort": "frame"},
    {"from": "asset", "to": "person", "fromPort": "image", "toPort": "image"},
    {"from": "person", "to": "report", "fromPort": "result", "toPort": "result"}
  ],
  "layout": {
    "snap": {"x": 80, "y": 160},
    "asset": {"x": 320, "y": 160},
    "person": {"x": 560, "y": 160},
    "report": {"x": 800, "y": 160}
  }
}
~~~

layout 只服务未来的视图层。Runtime 忽略布局字段。config 由节点 manifest 声明的 JSON Schema 校验，事件解释也属于 event.reporter 的配置，因此前端可以显示“是否有人”“有人”“无人”等业务语义，不需要让用户直接填写 hasPerson=true。

### 6.3 节点 manifest 契约

每个插件版本发布时需要提供经过可信校验的 manifest projection。第一阶段至少包含以下字段：

~~~json
{
  "apiVersion": "vision.plugin.v1",
  "id": "lunasaw.yolo-person",
  "version": "1.0.0",
  "executorType": "PYTHON",
  "entrypoint": "app.person_detector",
  "inputPorts": [
    {"name": "image", "mediaType": "image.asset", "schema": "schemas/image-asset-input.json"}
  ],
  "outputPorts": [
    {"name": "result", "mediaType": "vision.person.result", "schema": "schemas/person-result.json"}
  ],
  "configSchema": "schemas/person-config.json",
  "inputSchema": "schemas/person-input.json",
  "outputSchema": "schemas/person-result.json",
  "capabilities": ["CPU", "STATELESS_FRAME"],
  "runtimeProfiles": ["py311-cpu"]
}
~~~

端口兼容只允许发布时声明的类型和 schema。Runtime 不根据 Java 类名或插件自报字段猜测输入输出。未知端口、重复节点 ID、多个入口、环路或 schema 不兼容均拒绝发布。

## 7. 任务数据模型

### 7.1 业务长任务复用

任务类型使用 VISION_PIPELINE。第一阶段沿用核心任务表的 taskMode=ONCE，把一次任务执行解释为一个持续运行会话。这样可以复用现有任务租约、心跳、取消和 lease recovery，不需要把每一帧都写成业务任务执行。

任务创建时的核心 payload 为不可变快照：

~~~json
{
  "payloadVersion": 1,
  "runtimeMode": "CONTINUOUS",
  "orchestration": {
    "id": "orch_person_presence",
    "releaseId": "orcr_01J...",
    "graphSha256": "<64 hex>",
    "planSha256": "<64 hex>"
  },
  "source": {
    "deviceId": "sim-device-01",
    "channelId": "channel-01",
    "sourceMode": "DEVICE_CHANNEL"
  },
  "sampling": {
    "intervalSeconds": 5,
    "frameTtlSeconds": 900
  },
  "pluginPins": [
    {
      "nodeId": "person",
      "pluginId": "lunasaw.yolo-person",
      "pluginInstanceId": "yolo-person-default",
      "version": "1.0.0",
      "bundleSha256": "<64 hex>",
      "profile": "py311-cpu",
      "modelAsset": {
        "id": "person-model-v1",
        "sha256": "<64 hex>"
      }
    }
  ]
}
~~~

releaseId 和 graphSha256 必须在任务创建前由服务端查询得到。客户端提交的 plugin pins 只用于请求回显和幂等摘要，服务端按 release 重新生成并保存，不接受客户端替换 bundle SHA、插件实例、profile 或模型资产摘要。

### 7.2 新增领域表

以下表建议同步维护 SQLite、MySQL 和 PostgreSQL 全量脚本以及增量迁移。字段名沿用当前表的下划线风格。

#### tb_vision_orchestration

| 字段 | 说明 |
| --- | --- |
| orchestration_id | 稳定业务 ID |
| owner_type, owner_id, organization_id | 所有权和权限范围 |
| name, description | 展示信息 |
| draft_revision | 当前草稿修订号 |
| published_revision_id | 当前发布版本指针 |
| state | DRAFT/ACTIVE/REVOKED |
| version, create_time, update_time | CAS 和审计 |

唯一键为 orchestration_id。同一所有者下的名称是否允许重复交给产品契约确定，Runtime 不依赖名称判断身份。

#### tb_vision_orchestration_revision

| 字段 | 说明 |
| --- | --- |
| revision_id | 稳定发布或草稿 ID |
| orchestration_id, revision_no | 编排及递增修订号 |
| state | DRAFT/PUBLISHED/REVOKED |
| graph_json | 规范化图 JSON，包含节点、边、配置和布局 |
| compiled_plan_json | LiteFlow 编译计划和节点绑定摘要 |
| graph_sha256 | 图规范化摘要 |
| plan_sha256 | 编译计划摘要 |
| created_by, created_at | 发布或草稿操作者 |
| published_at, revoked_at | 生命周期时间 |
| version | CAS 修订 |

唯一键为 (orchestration_id, revision_no)，graph_sha256 和 plan_sha256 建索引。发布后禁止更新 graph_json、compiled_plan_json 和摘要。

#### tb_vision_plugin_contract

| 字段 | 说明 |
| --- | --- |
| site_key, plugin_id, plugin_version | 插件身份 |
| manifest_sha256 | manifest 摘要 |
| executor_type | BUILTIN/PYTHON/JAVA |
| entrypoint | 受信入口标识 |
| ports_json | 输入输出端口及 media type |
| config_schema_json | 节点配置 schema |
| input_schema_json, output_schema_json | 数据 schema |
| capabilities_json | CPU、GPU、状态能力等 |
| contract_sha256 | projection 摘要 |
| created_at | 生成时间 |

该表只能由可信制品投影接入器写入。管理 API 只读展示，不接受用户直接提交 schema。

#### tb_vision_pipeline_task

| 字段 | 说明 |
| --- | --- |
| task_id | 对应 tb_biz_task.task_id，唯一 |
| orchestration_id, release_id | 编排身份和不可变版本 |
| release_sha256, plan_sha256 | 任务绑定摘要 |
| device_id, channel_id | 设备和通道事实 |
| device_name_snapshot, channel_name_snapshot | 创建时展示快照 |
| interval_seconds | 首期固定为 5 |
| frame_ttl_seconds | 普通处理帧 TTL |
| transition_retention | 首期为 EVENT_EVIDENCE |
| latest_asset_id, latest_frame_at | 最近帧指针和时间 |
| last_frame_seq | 诊断序列，不作为事件唯一键 |
| source_mode | DEVICE_CHANNEL 或 SIMULATOR_DEBUG |
| runtime_health | HEALTHY/DEGRADED/RECOVERING |
| consecutive_invalid_frames, last_invalid_at, last_error_code | 连续无效结果和最近错误摘要 |
| blocked_reason | 设备、通道、权限或插件不可用时的阻塞原因 |
| version, create_time, update_time | CAS 和审计 |

索引为 device_id, channel_id, update_time 和 release_id, create_time。设备和通道删除、权限收回或通道不属于当前站点时，新任务创建和运行时租约刷新都必须拒绝。

任务领取时由数据库 CAS 递增 fencing token。状态、资产保留请求、事件和 outbox 写入都必须携带当前 token，旧 Worker 的迟到结果直接拒绝。单 Runtime 单节点可以使用 SQLite，多 Worker 运行必须使用共享 MySQL 或 PostgreSQL。

连续多帧没有有效检测结果时只更新 runtime_health、连续失败计数和诊断摘要。最后稳定的 personPresence 不被改写，任务仍保持运行。恢复有效结果后将 runtime_health 设为 HEALTHY 并清零连续失败计数，恢复本身不产生状态变化事件。

#### tb_vision_pipeline_state

| 字段 | 说明 |
| --- | --- |
| task_id, node_id, state_key | 状态所属任务、节点和逻辑键 |
| value_type, value_json, value_sha256 | 当前状态值及摘要 |
| last_observed_at | 最近一次有效观察时间 |
| last_transition_at | 最近一次状态变化时间 |
| last_event_id | 最近一次变化事件 ID |
| version | CAS 版本 |
| update_time | 更新时间 |

首期 state_key 固定为 personPresence。状态值为 true、false 或 UNKNOWN。UNKNOWN 不改变已确认的 true/false，也不产生有人或无人事件。

#### tb_vision_pipeline_checkpoint

该表只保存每个任务当前正在处理的 frame checkpoint，不保存无限增长的 frame 历史。

| 字段 | 说明 |
| --- | --- |
| task_id | 任务唯一键 |
| execution_id, frame_id | 当前执行和帧身份 |
| completed_node_id | 最近完成且已持久化的节点 |
| image_asset_id | 已经 READY 的图像资产引用，可为空 |
| checkpoint_status | IN_PROGRESS/READY/COMPLETED/FAILED |
| input_sha256 | 当前 frame 输入摘要 |
| fencing_token | 写入 checkpoint 时持有的任务租约 fencing token |
| version, update_time | CAS 和恢复时间 |

图像资产变为 READY 后先写入 checkpoint。Runtime 或 Python worker 崩溃后，lease recovery 回收未完成执行，新的 attempt 读取 checkpoint，从最近持久化节点继续。checkpoint 只保留短期诊断和恢复所需的数据，frame 完成后清理或标记为 COMPLETED。

#### tb_vision_asset_retention_request

状态变化事件产生后，证据帧的长期保留由独立请求驱动，避免资产保留失败回滚已经生成的事件。

| 字段 | 说明 |
| --- | --- |
| request_id | 保留请求唯一键 |
| asset_id, event_id, task_id | 资产、事件和任务关联 |
| requested_policy | 首期为 EVENT_EVIDENCE |
| grace_until | 资产保留重试期间的临时宽限截止时间 |
| status | PENDING/PROCESSING/SUCCEEDED/MANUAL |
| attempt_count, next_retry_at | 重试计数和下次重试时间 |
| last_error | 最近一次失败摘要 |
| fencing_token | 创建请求时持有的任务租约 token |
| version, update_time | CAS 和审计 |

状态变化事务内写入该请求。资产保留 worker 随后尝试把 `tb_image_asset` 升级为 EVENT_EVIDENCE 并清除 `expires_at`。TTL 清理器在 `grace_until` 到期前跳过存在 PENDING 或 PROCESSING 请求的资产，进入 MANUAL 后继续保留并等待人工处理。保留重试失败不会阻塞事件 outbox 投递，也不会删除事件事实。

### 7.3 复用的现有表

| 现有表 | 复用方式 |
| --- | --- |
| tb_biz_task | 保存 VISION_PIPELINE 任务状态、所有者、取消和审计 |
| tb_biz_task_execution | 保存一个持续执行的 claim、attempt、lease、worker node 和递增 fencing token |
| tb_biz_task_event | 保存任务生命周期和失败事件 |
| tb_image_asset | 保存截图资产、expires_at、存储引用和保留策略 |
| tb_image_asset_source | source_type=VISION_FRAME，记录 task/execution/device/channel 快照 |
| tb_vision_plugin_version | 校验插件版本为 PUBLISHED，读取 bundle 和 profile 摘要 |
| tb_vision_plugin_event_execution | 绑定受信执行上下文和事件提交租约 |
| tb_vision_plugin_event | 保存状态变化事件的 canonical payload |
| tb_vision_plugin_event_outbox | 事务内写入，异步交给 SSE 或协议 sink，保存 delivery 状态、重试时间、幂等键和 transition sequence |
| tb_vision_asset_retention_request | 事务内写入，异步升级状态变化事件的证据资产保留策略 |

普通 frame 不新增永久历史表。最近帧由 tb_vision_pipeline_task.latest_asset_id 指向，过期资产由图像保留扫描器清理。状态变化事件在 payload 中保存 imageAssetRef，并通过 retention request 异步把该资产的 retention 改为 EVENT_EVIDENCE。请求处理期间的临时宽限期阻止 TTL 抢先清理，事件历史可以长期回看。

## 8. 节点与能力端口

### 8.1 运行时 envelope

每个节点都接收统一的 VisionNodeExecutionContext。上下文由平台创建，插件只能读取允许的字段。

~~~json
{
  "taskId": "btask_01J...",
  "executionId": "bexec_01J...",
  "attempt": 1,
  "frameId": "frame_000001",
  "observedAt": "2026-12-29T04:00:00.000Z",
  "source": {"deviceId": "sim-device-01", "channelId": "channel-01"},
  "orchestration": {"releaseId": "orcr_01J...", "graphSha256": "<64 hex>"},
  "capabilities": ["SNAPSHOT", "IMAGE_ASSET", "IMAGE_ACCESS", "TASK_STATE", "EVENT_OUTBOX"]
}
~~~

claimToken、ZLM secret、数据库连接、绝对路径和 Redis key 不出现在 envelope。

### 8.2 四个首期节点

#### zlm.getSnap

- 通过设备和通道事实解析当前媒体路由，不能使用任务 payload 中的任意 URL。
- 复用 MediaSnapshotAdapter，最终由 ZlmMediaSnapshotAdapter 调用 ZLM getSnap。
- 输出 image.frame，包含 Runtime 内部的 blobHandle、尺寸、content type、checksum 和 capturedAt。blobHandle 只用于本次 Runtime 内部传递，不进入编排 JSON，也不作为 YOLO 的业务输入。
- 检查 ZLM 默认 logo.png 占位结果，异常时输出稳定的 SNAPSHOT_UNAVAILABLE。
- 临时文件在节点返回或异常退出后关闭并删除。
- 截图超时、空文件、文件不存在、路径异常或默认占位图进入有限重试。重试仍失败时跳过当前 frame，不生成 imageAssetRef，不调用 YOLO，任务继续等待下一次采样。

#### image.asset.store

- 使用现有 ImageStorageService.stage/promote 和图像资产领域事务登记资产，状态按 STAGING → READY 或 FAILED 流转。
- 资产来源为 VISION_FRAME，绑定 task、execution、device 和 channel。
- 输入只接受 Runtime 内部的 blobHandle，输出 image.asset，包含 READY 状态的 imageAssetRef、checksum、contentType 和受控读取 grant。
- 读取 grant 由 AssetReadClient 和 ImageAccessCapability 生成，具体可以映射到内部 http 或 file 读取，但不能暴露绝对路径、存储密钥或公网 URL，也不能被插件改写。
- 普通帧设置 expiresAt。报告节点确认状态变化后，在状态事务中写入 EVENT_EVIDENCE retention request 和临时宽限期。独立保留 worker 再升级资产策略并清除过期时间，避免保留失败阻塞事件生成。
- ZLM 已经成功得到的截图载荷在资产处理失败时复用同一份内容进行有限重试，不重新调用 ZLM。重试仍失败后，对应资产记录标记为 FAILED，当前 frame 被跳过，后续 YOLO 不读取 FAILED 资产。

#### yolo.person

- 通过 PythonPluginExecutor 调用发布的 Python bundle 和 py311-cpu profile。
- 输入只包含 READY 状态的 imageAssetRef、受控读取 grant、节点 config 和执行超时。
- 输出必须通过 manifest 的 outputSchema 校验，至少包含 hasPerson、confidence、imageAssetRef 和 observedAt。
- hasPerson 是机器字段。编排中的 event.reporter 负责将其解释为“是否有人”“有人”和“无人”。
- Python worker 返回非法 JSON、错误摘要、过期 grant 或超时，当前 frame 失败，任务仍等待下一次采样。连续失败由运行指标和任务摘要体现。
- asset 已经 READY 但 Python Runtime 读取失败时，暂时性读取错误进入有限重试。资产不存在或已经过期时直接跳过当前 frame。读取失败不重新调用 ZLM，也不把当前 frame 当作无人结果。
- YOLO 插件执行中的暂时性错误进入有限重试。仍然失败时跳过当前 frame，任务继续运行。返回结果不符合 outputSchema 时记录插件错误并跳过当前 frame。任何执行失败都不能转换为 hasPerson=false，也不能触发状态变化事件。

#### event.reporter

- 读取编排配置中的 state.path、值映射、事件类型、展示名称和证据路径。
- 通过 RuntimeStateCapability 读取 tb_vision_pipeline_state 当前值。
- 对首次有效观察只写基线，不产生事件。相同值只更新 last_observed_at，不重复发送。
- 只有 false → true 和 true → false 进入事件事务。状态 CAS 成功后，写 canonical event、outbox 和证据 retention request。
- 输出 event.result，包含 changed、前值、当前值、展示 label、eventId 和 imageAssetRef。
- 本地事件事实和 outbox 提交成功后，当前 frame 即可完成。外部 sink 的投递失败由独立 outbox worker 重试，不阻塞任务后续帧。
- 首次得到有效检测结果时只建立稳定状态基线。无论初始结果是有人还是无人，都不立即上报。后续有效结果只有在值发生变化时才产生事件。
- 首期不增加连续帧防抖。只要结果有效，每次有人与无人之间的变化都生成一条事件。

## 9. Python 多插件 Runtime

### 9.1 运行形态

Python runtime 由 PythonRuntimeSupervisor 管理。worker 按 (pluginId, pluginInstanceId, version, bundleSha256, profileId) 归属，代码包、依赖环境和模型资产在 worker 启动时固定。第一阶段 Worker 与 Runtime 同机，通过本地受控 transport 和 AssetReadClient 发送 job，不能通过 HTTP 请求让 worker 执行任意命令或下载 URL。

Worker 采用长驻进程形态，模型按插件实例加载并在多个 frame 间复用，不能按每帧启动 Python 进程。运行规模扩大时，同一 profile 可以切换为有界 worker pool，节点协议不变。Supervisor 必须对 CPU、GPU、任务数、单任务并发、单帧时长和图像大小执行资源限制。

### 9.2 实时 job 协议草案

~~~json
{
  "protocol": "voglander.vision.runtime.v1",
  "jobId": "job_01J...",
  "taskId": "btask_01J...",
  "executionId": "bexec_01J...",
  "attempt": 1,
  "plugin": {
    "id": "lunasaw.yolo-person",
    "instanceId": "yolo-person-default",
    "version": "1.0.0",
    "bundleSha256": "<64 hex>",
    "detector": "person.presence",
    "profile": "py311-cpu",
    "modelAsset": {"id": "person-model-v1", "sha256": "<64 hex>"}
  },
  "input": {
    "image": {
      "imageAssetRef": "img_01J...",
      "readGrant": "opaque-internal-grant",
      "expiresAt": "2026-12-29T04:00:20.000Z",
      "sha256": "<64 hex>",
      "contentType": "image/jpeg"
    }
  },
  "params": {"confidenceMin": 0.65},
  "deadlineAt": "2026-12-29T04:00:15.000Z"
}
~~~

响应只接受以下形状：

~~~json
{
  "protocol": "voglander.vision.runtime.v1",
  "jobId": "job_01J...",
  "status": "SUCCEEDED",
  "output": {
    "hasPerson": true,
    "confidence": 0.94,
    "imageAssetRef": "img_01J...",
    "observedAt": "2026-12-29T04:00:00.000Z"
  },
  "runtime": {"profile": "py311-cpu", "durationMs": 83}
}
~~~

worker 必须校验 job 的 bundle SHA、plugin instance、model asset SHA、profile、任务 fencing token 和 grant 有效期。它通过 AssetReadClient 读取 imageAssetRef，不能读取绝对路径或直接连接存储。它不能返回未经 manifest schema 校验的 output。worker 崩溃只影响当前 frame，supervisor 记录失败并按退避策略重启，下一次 5 秒采样重新执行。

### 9.3 与现有 runner 的关系

现有 plugins/vision-runtime/runner/offline_runner.py 继续负责制品自检和发布门禁。第一阶段增加同一 manifest 和 job schema 的实时执行入口，复用 bundle 摘要、profile 锁和资源限制。实时入口不接受 ZIP、用户命令、任意 URL 或宿主路径，也不绕过静态校验。

## 10. 事件解释和状态变化

### 10.1 事件定义由编排人配置

event.reporter 的 config 是事件定义的来源。前端将来读取 manifest 的 configSchema 生成表单，表单中展示业务语义字段。

以 hasPerson 为例，用户看到的配置和事件内容是：

| 配置或结果 | 展示 |
| --- | --- |
| 状态字段 | 是否有人 |
| true | 有人，code 为 PERSON_PRESENT |
| false | 无人，code 为 PERSON_ABSENT |
| 变化条件 | 仅状态变化时上报 |
| 证据 | 关联状态变化时的图像资产 |

Runtime 内部使用 JSON Pointer，例如 /hasPerson。第一阶段不允许任意脚本、SpEL 或 JavaScript 表达式。值映射、展示 label、severity 和证据字段都来自经过 schema 校验的 JSON 配置。

### 10.2 事件事务

~~~mermaid
sequenceDiagram
    participant F as frame slot
    participant R as event.reporter
    participant S as pipeline state
    participant E as plugin event store
    participant O as event outbox
    participant Q as retention request

    F->>R: result.hasPerson=true
    R->>S: 读取 personPresence
    R->>R: 解析值并判断是否变化
    R->>S: CAS 写当前值和 transition time
    R->>Q: 写入证据 retention request
    R->>E: 写 canonical event
    R->>O: 写 outbox
    O-->>R: 提交成功
~~~

状态 CAS、事件写入、outbox 写入和 retention request 使用同一数据库事务。文件对象已经在前一个节点完成落盘，事务只改变元数据和生命周期请求，因此不会把网络或文件 I/O 放进事件事务。本地事务提交失败时不确认状态变化，当前 frame 按错误策略处理。事务提交成功后的外部投递失败只改变 outbox delivery 状态，不回滚状态，也不阻塞任务。证据资产提升由 retention worker 独立重试。提升失败时事件仍保留在 outbox，资产在临时宽限期内不会被 TTL 清理，进入人工处理状态后继续保留。

状态变化事件的 payload 至少包含：

~~~json
{
  "eventType": "voglander.person.presence.changed.v1",
  "displayName": "人员状态变化",
  "taskId": "btask_01J...",
  "deviceId": "sim-device-01",
  "channelId": "channel-01",
  "observedAt": "2026-12-29T04:00:00.000Z",
  "transition": {"from": false, "to": true},
  "state": {"code": "PERSON_PRESENT", "label": "有人", "value": true},
  "data": {"hasPerson": true, "confidence": 0.94},
  "evidence": {"imageAssetRef": "img_01J..."}
}
~~~

事件协议 sink 采用接口 VisionEventSink。第一阶段实现 PLATFORM_OUTBOX，提交后由 Voglander 的事件投递器向 SSE 和内部事件查询提供服务。HTTP webhook、MQTT 或其他协议作为后续 sink 实现，不在 frame 事务中直接调用远端。outbox row 必须保留 imageAssetRef、from/to 状态、transition sequence 和幂等键。投递器按 delivery 状态、attempt count 和 next retry time 独立重试，成功后记录 delivered，失败保留待重试或最终失败事实。投递请求超时且目标可能已接收时，重试必须保持相同幂等键、相同事件内容和相同 imageAssetRef，接收方按幂等键去重。幂等键由 taskId、reporter nodeId 和状态版本组成，重复投递返回已处理结果。每条消息携带 transition sequence，消费端负责处理同一任务的顺序和重复消费。超过自动重试边界后进入 DEAD_LETTER 并告警，支持人工重试，不能删除事件事实。

事件的标准图像字段始终为 imageAssetRef。需要访问链接的具体协议由 sink adapter 按权限生成短期 accessUrl，不能把图像字节直接编码进事件，也不能把未经权限校验的 URL 写入事件事实。

## 11. 端到端执行流程

### 11.1 发布编排

1. 管理员或编排服务创建 draft。
2. 服务读取已发布插件的 trusted contract。
3. 校验图的节点、边、端口、schema、配置、入口和出口。
4. 对 event.reporter 校验 JSON Pointer、状态类型、值映射和证据路径。
5. 规范化 JSON，生成 graphSha256。
6. 编译为 LiteFlow plan，生成 planSha256 和确定性的 chain ID。
7. 以 CAS 发布 revision。发布版本不可编辑。

### 11.2 创建任务

1. 用户选择设备和通道。设备、通道、组织和权限由 Voglander 现有 Manager 校验。
2. 用户选择 PUBLISHED orchestration release。
3. 服务检查每个 plugin pin、插件实例、模型资产和 profile 仍然可用，source channel 可以解析媒体。已废弃或不可用的插件版本不能用于新任务。
4. 服务通过 BizTaskCreateService 创建 VISION_PIPELINE 任务，taskMode=ONCE，plannedCount=1，立即生成一个 PENDING execution。
5. 服务写入 tb_vision_pipeline_task，固化 source、release、plan 和 bundle 摘要。
6. 返回 task ID。任务创建接口不启动外部进程，也不返回 ZLM secret 或访问 URL。

### 11.3 Worker 启动

1. BizTaskScheduler 和 BizTaskDispatcher 发现待执行的 VISION_PIPELINE execution。
2. BizTaskWorker 通过 claim token、lease CAS 和递增 fencing token 领取 execution。
3. VisionPipelineTaskHandler 读取 task payload 和 pipeline extension，校验 release SHA 和当前状态。
4. Handler 解析设备和通道的媒体路由，取得短期媒体 lease。
5. Handler 启动或租用对应插件实例的长驻 Python profile worker，准备 LiteFlow chain。模型只在 worker 生命周期内加载一次。
6. Handler 进入 frame loop，持续 heartbeat，并监听取消请求。

frame loop 使用单飞规则。每个任务同一时刻最多处理一个 frame。5 秒周期到达而上一帧仍在处理时，直接记录 skipped_busy，不进入等待队列，不并行处理同一通道。下一周期继续尝试。

每个 frame 和节点写入都携带当前 execution 的 fencing token。Runtime 在提交状态、checkpoint、资产保留请求和事件时再次校验租约，旧 Worker 的迟到结果只记录为 stale execution，不得覆盖当前任务事实。

### 11.4 单帧处理

~~~mermaid
sequenceDiagram
    participant L as VisionFrameLoop
    participant F as LiteFlow chain
    participant Z as zlm.getSnap
    participant S as image.asset.store
    participant Y as yolo.person
    participant R as event.reporter
    participant P as Python worker

    L->>L: heartbeat and cancellation check
    L->>F: execute new frame slot
    F->>Z: capture device/channel snapshot
    Z-->>F: image.frame
    F->>S: stage and promote image
    S-->>F: image.asset + access grant
    F->>Y: invoke Python plugin
    Y->>P: runtime job with grant
    P-->>Y: hasPerson result
    Y-->>F: person.result
    F->>R: evaluate state transition
    R-->>F: changed or unchanged event.result
    F-->>L: frame outcome and metrics
    L->>L: sleep until next 5-second slot
~~~

单帧失败只中断当前 frame。ZLM 暂不可用时先执行有限重试，仍失败则跳过当前 frame，不创建 imageAssetRef，也不进入 YOLO。截图已经成功后，图像资产处理失败只复用同一截图载荷重试，不再次调用 ZLM。资产重试耗尽后将资产标记为 FAILED，跳过当前 frame，后续 YOLO 不读取 FAILED 资产。asset 已经 READY 但 Python Runtime 读取失败时，暂时性错误只重试读取，资产不存在或已经过期时直接跳过当前 frame。读取失败不重新调用 ZLM，也不把该帧当作无人结果。YOLO 执行暂时性错误只进行有限重试，仍失败或 outputSchema 校验失败时记录插件错误并跳过当前 frame。任何执行失败都不能转换为 hasPerson=false，也不能触发状态变化事件。事件本地事务提交失败时不确认状态变化，当前 frame 按错误策略处理。outbox 已提交但外部 sink 投递失败时由独立 outbox worker 重试，任务继续处理后续帧。状态变化事件已经生成但证据资产提升长期保留失败时，retention worker 独立重试，事件继续投递，临时宽限期阻止该资产被 TTL 清理，超过重试边界后进入人工处理状态。普通处理帧 TTL 到期但物理删除失败时先标记 EXPIRED，由清理器独立重试并告警，不影响任务处理。CacheService 或 BlobStore 暂时不可用时对当前 frame 有限重试，仍失败就跳过当前 frame 并记录降级状态。连续多帧没有有效检测结果时保持最后稳定状态，不产生有人或无人事件，记录连续失败计数和任务降级状态，任务继续等待后续有效结果。编排结构错误、release SHA 不匹配、插件撤销、插件实例不可用、设备或通道失效、权限失效属于任务级错误，任务进入受控失败、BLOCKED 或取消状态。

### 11.5 停止、重启和恢复

- 用户暂停任务后，任务进入 PAUSING。Handler 停止创建新 frame，允许当前 frame 完成，再释放媒体 lease 并将任务置为 PAUSED。恢复时沿用暂停前最后稳定状态，恢复后的第一帧有效结果与该状态比较，发生变化时可以生成事件。
- 用户停止或取消任务后，任务进入 CANCELLING。Handler 取消当前 frame，清理 blobHandle、临时读取 grant 和未完成节点上下文，关闭媒体 lease 和 Python job，再返回可提交的停止结果。核心 completion transaction 将任务置为 CANCELLED。
- Runtime 或 Python worker 在一帧处理中崩溃时，旧 claim 在 lease 到期后进入现有 retry 或 failed 流程。新的 attempt 读取 tb_vision_pipeline_checkpoint，从最近已持久化的节点继续。已有 READY assetRef 时不重新调用 ZLM，使用执行幂等键避免重复事件。资产和任务状态恢复后，任务继续运行。
- 任务重启不能依赖 JVM 内存里的上一次 hasPerson。状态必须从 tb_vision_pipeline_state 读取。
- 同一次 transition 因网络重试再次进入 reporter 时，state CAS 和事件唯一键让结果保持单次提交。相同 event ID 的同摘要请求返回已接受事实，摘要不同则拒绝冲突。
- 任务撤销或插件版本撤销后，新任务禁止创建。运行中的任务按显式撤销策略停止并保留已经产生的事件和证据。

### 11.6 多 Worker 竞争和资源切换

- 数据库 lease 是唯一权威。Worker A 和 Worker B 指两个 Runtime Worker 实例或进程，不指 ZLM 和 Python 插件。
- 新 Worker 领取任务时递增 fencing token。所有状态、checkpoint、资产保留请求和事件写入都必须匹配当前 token，旧 Worker 的迟到结果被拒绝。
- 设备或通道失效、权限收回或媒体事实无法解析时，任务进入 BLOCKED，停止新 frame 并告警。绑定恢复且权限重新通过后，任务才允许恢复。
- CacheService 或 BlobStore 运行中切换 provider 时，新 provider 只处理新 frame。已有 blobHandle 继续由原 provider 读取到完成或过期，不能跨 provider 猜测路径。

## 12. 配置和开关

建议使用独立前缀，避免复用现有 voglander.vision 的合成演练配置：

~~~yaml
voglander:
  vision-runtime:
    enabled: false
    frame-interval-seconds: 5
    frame-ttl-seconds: 900
    max-concurrent-pipelines: 32
    frame-timeout-seconds: 30
    event-outbox-batch-size: 100
    cache:
      provider: local
    blob-store:
      provider: local
      root: ${voglander.data-dir}/vision-assets
    limits:
      max-cpu-tasks: 8
      max-gpu-tasks: 1
      max-concurrent-per-task: 1
      max-image-bytes: 10485760
    python:
      enabled: true
      transport: uds
      worker-start-timeout-seconds: 15
      max-restarts-per-minute: 6
~~~

enabled=false 是部署阶段的安全默认值。开发 profile 在模拟设备默认启用且 ZLM 可用时打开 runtime。模拟设备的默认开启只影响调试素材和设备注册，不会让生产任务自动绑定模拟设备。

第一阶段默认 LocalCacheProvider、LocalBlobStore 和单 Runtime 单节点。Redis、MinIO、S3 和多 Worker 需要显式配置，并且多 Worker 只能使用共享 MySQL 或 PostgreSQL。必须有明确的并发上限和有界队列。没有可用 Python worker、编排引擎或媒体节点时，任务返回可诊断的不可用状态，不能静默切换到宿主 Python、CPU 假成功或其他未授权来源。

## 13. API 草案与权限

正式接口需要先在 Apifox 评审。建议使用独立 namespace，避免覆盖已有合成演练接口。

| 方法 | 路径 | 作用 |
| --- | --- | --- |
| POST | /api/v1/vision/orchestrations | 创建草稿 |
| PUT | /api/v1/vision/orchestrations/{id}/draft | 更新草稿，带 expectedRevision |
| GET | /api/v1/vision/orchestrations/{id} | 读取草稿、发布版本和校验结果 |
| POST | /api/v1/vision/orchestrations/{id}:validate | 只校验，不发布 |
| POST | /api/v1/vision/orchestrations/{id}:publish | 发布不可变 revision |
| POST | /api/v1/vision/pipeline-tasks | 创建设备+通道+release 绑定任务 |
| GET | /api/v1/vision/pipeline-tasks/{taskId} | 读取任务、最新帧和运行状态 |
| POST | /api/v1/vision/pipeline-tasks/{taskId}:pause | 暂停新帧，等待当前帧完成 |
| POST | /api/v1/vision/pipeline-tasks/{taskId}:resume | 沿用状态恢复采样 |
| POST | /api/v1/vision/pipeline-tasks/{taskId}:cancel | 幂等停止任务 |
| GET | /api/v1/vision/pipeline-tasks/{taskId}/events | 按事件游标读取状态变化事件 |
| GET | /api/v1/vision/pipeline-tasks/{taskId}/latest-frame | 读取当前最新帧的受控访问响应 |

权限沿用现有认证和资源范围。建议新增的权限码为 Vision:Orchestration:Query、Vision:Orchestration:Write、Vision:Orchestration:Publish、Vision:Pipeline:Query、Vision:Pipeline:Create 和 Vision:Pipeline:Control。设备和通道的访问仍由既有设备权限判断，不能只凭任务所有者放行。

API 不返回以下内容：

- ZLM secret、RTSP 密钥和 Python worker token。
- 任务 claim token、Redis lock value 和绝对文件路径。
- 插件原始异常堆栈和未脱敏 payload。
- 未经权限校验的图像 URL。

## 14. 错误和可观测性

### 14.1 稳定错误码

| 错误码 | 说明 | 任务影响 |
| --- | --- | --- |
| ORCHESTRATION_RELEASE_NOT_FOUND | release 不存在或已撤销 | 创建拒绝 |
| ORCHESTRATION_GRAPH_INVALID | 图结构或端口不合法 | 发布拒绝 |
| ORCHESTRATION_PLAN_HASH_MISMATCH | 运行时计划摘要不匹配 | 任务失败 |
| VISION_SOURCE_UNAVAILABLE | 设备、通道或 ZLM 截图暂不可用 | 当前 frame 失败 |
| VISION_IMAGE_ASSET_FAILED | 图像 staging/promote 或资产登记失败 | 当前 frame 失败 |
| VISION_PYTHON_WORKER_UNAVAILABLE | Python worker 未就绪 | 当前 frame 失败，按退避恢复 |
| VISION_PLUGIN_OUTPUT_INVALID | output 不符合 manifest schema | 当前 frame 失败 |
| VISION_STATE_CONFLICT | 状态 CAS 冲突 | 重新读取并幂等处理 |
| VISION_EVENT_OUTBOX_FAILED | 事件和 outbox 事务失败 | 当前 frame 失败，保留可诊断资产 |
| VISION_EVENT_OUTBOX_DEAD_LETTER | Outbox 超过自动重试边界 | 死信告警，支持人工重试，任务继续运行 |
| VISION_ASSET_RETENTION_FAILED | 状态变化证据资产长期保留失败 | 独立重试或人工处理，事件继续投递 |
| VISION_FRAME_TTL_DELETE_FAILED | 普通处理帧物理删除失败 | 标记 EXPIRED，后台重试并告警 |
| VISION_CACHE_UNAVAILABLE | CacheService provider 暂不可用 | 当前 frame 失败，任务降级 |
| VISION_BLOB_STORE_UNAVAILABLE | BlobStore provider 暂不可用 | 当前 frame 失败，任务降级 |
| VISION_TASK_BLOCKED | 设备、通道、权限或插件事实不可用 | 任务进入 BLOCKED |
| VISION_RUNTIME_REVOKED | 运行中的插件或 release 被撤销 | 任务停止 |

### 14.2 指标

指标标签只使用有限集合，例如 pluginId、pluginVersion、profile、nodeKind 和 errorCode。不把 taskId、deviceId、channelId、assetId、URL 或用户 ID 放入高基数指标标签。

建议指标包括：

- vision_pipeline_active_tasks
- vision_pipeline_frame_total{status}
- vision_pipeline_frame_skipped_busy_total
- vision_pipeline_frame_duration_ms
- vision_pipeline_node_duration_ms{nodeKind,pluginId}
- vision_pipeline_event_transition_total{eventType,transition}
- vision_pipeline_event_deduplicated_total
- vision_pipeline_event_outbox_dead_letter_total
- vision_pipeline_degraded_tasks
- vision_pipeline_python_worker_restarts_total{profile}
- vision_pipeline_frame_ttl_cleanup_total
- vision_pipeline_frame_ttl_delete_failed_total
- vision_pipeline_asset_retention_retry_total{status}
- vision_pipeline_asset_retention_pending
- vision_pipeline_latest_frame_age_seconds

## 15. 验收场景和测试边界

### 15.1 第一阶段必须通过的场景

1. 模拟设备默认启动，注册设备和通道，ZLM 能够通过现有媒体链路返回截图。
2. 发布包含四个节点的串行编排，graph SHA 和 plan SHA 稳定，重复发布被 CAS 拒绝。
3. 创建任务时校验设备、通道、release、插件实例、模型资产、profile 和权限，任务持久化完整绑定快照。
4. 任务 worker 每 5 秒创建 frame slot，执行四个节点并更新最新帧指针。
5. yolo.person 返回 hasPerson=true 时，前端可读取的事件语义为“是否有人 / 有人”，不要求前端解析裸字段。
6. 首次有效观察只建立基线。false → true 和 true → false 各产生一个事件，连续相同值不产生重复事件。
7. 状态变化事件关联的 asset 长期保留，普通处理帧按测试 TTL 删除，最新帧可查询直到过期。
8. worker 在事件事务提交后崩溃，重试不会再次产生同一 transition 事件。Runtime 或 Python worker 在已有 READY assetRef 的一帧中崩溃时，恢复从 checkpoint 继续，不重复调用 ZLM。
9. Python worker 超时、ZLM 返回占位图、ZLM 空文件或截图超时、图像存储失败和 output schema 错误不会推进状态，也不会让其他任务线程停止。ZLM 重试耗尽后不生成 imageAssetRef，当前 frame 被跳过，任务继续运行。资产处理重试复用同一截图载荷，不重新调用 ZLM，耗尽后资产为 FAILED，YOLO 不读取该资产。READY 资产读取失败时只重试读取，资产不存在或过期直接跳过，不重调 ZLM，也不产生无人结果。YOLO 暂时性执行错误进行有限重试，仍失败或 schema 校验失败时跳过当前 frame，不能转成 hasPerson=false，也不能产生状态变化事件。事件 outbox 已提交后外部投递失败由独立 worker 重试，不阻塞后续帧，事件记录保留 assetRef、状态变化和幂等键。
10. 5 秒周期到达而上一帧仍在处理时，新帧直接跳过，不进入等待队列，同一任务和通道始终单帧处理。
11. 连续多帧没有有效检测结果时保持最后稳定状态，不产生有人或无人事件，任务显示降级状态并继续运行。恢复有效结果后回到健康状态。
12. 首次有效结果无论有人还是无人都只建立基线，后续每个有效状态变化都生成事件。有人和无人快速抖动时，每次有效变化都生成事件，首期不增加防抖规则。
13. 事件投递请求超时且目标可能已接收时，使用相同幂等键、相同事件内容和相同 assetRef 重试，Outbox 直到成功或进入人工处理状态。
14. 状态变化事件已经生成但证据资产长期保留升级失败时，事件继续进入 outbox 投递，retention worker 独立重试，宽限期内 TTL 清理器跳过该资产，超过重试边界后进入人工处理状态。
15. 用户取消任务后停止下一帧，释放媒体和 worker 资源，任务最终为 CANCELLED。
16. release 被撤销或 graph SHA 不匹配时，新任务拒绝，运行任务按撤销策略停止。
17. 日志、响应、指标和事件中不出现 secret、claim token、绝对路径和原始异常堆栈。
18. 暂停任务时当前 frame 可以完成，新 frame 不再创建。恢复后沿用最后稳定状态，第一帧有效结果按状态变化规则处理。
19. 停止任务时取消当前 frame，清理 blobHandle、临时 grant 和未完成节点上下文，任务最终为 CANCELLED。
20. 两个 Worker 竞争同一任务时，数据库 lease 和 fencing token 只允许当前持有者写入状态、checkpoint、资产保留请求和事件，旧 Worker 的迟到结果被拒绝。
21. 设备、通道、权限或媒体事实失效时任务进入 BLOCKED 并告警，修复绑定和权限后才允许恢复。
22. Outbox 超过自动重试边界时进入 DEAD_LETTER 并告警，支持人工重试，任务继续运行且事件事实保留。
23. 事件使用 imageAssetRef 作为标准图像字段。需要 URL 的 sink 按权限生成短期 accessUrl，不把图像字节写入事件。
24. 状态变化与 Outbox 写入采用原子事务。事务成功前不提交新状态和事件，失败时任务继续运行并记录降级状态。
25. 普通处理帧 TTL 到期但物理删除失败时标记 EXPIRED，后台独立重试并告警，不影响后续帧。
26. CacheService 或 BlobStore 暂时不可用时当前 frame 有限重试，仍失败则跳过并降级。provider 切换时已有 blobHandle 继续由原 provider 读取到完成或过期。
27. 已发布编排引用的插件版本不能删除，只能标记废弃。已有任务继续执行，新编排不能再引用该版本。

### 15.2 选测范围

后端实现阶段按受影响路径选测，不默认运行全量：

- OrchestrationValidator、canonical hash 和 LiteFlow compile 单测。
- VisionPipelineTaskHandler 的 fake ZLM、fake storage、fake Python executor 集成测试。
- VisionPipelineStateManager 的首次基线、重复值、变化和并发 CAS 测试。
- VisionPluginEventCore 的重复事件、摘要冲突、租约失效和 outbox 回滚测试。
- 任务暂停、恢复、停止取消、BLOCKED 恢复和 fencing token 竞争测试。
- retention request、普通帧 TTL 删除失败、Outbox DEAD_LETTER 和人工重试测试。
- LocalCacheProvider、RedisCacheProvider、LocalBlobStore 及 provider 切换期间 blobHandle 生命周期测试。
- SQLite 新增表、索引和重启恢复测试。MySQL/PostgreSQL 迁移在对应契约门禁中执行。
- 现有 ZlmMediaSnapshotAdapterTest、图像资产事务测试和业务任务租约测试的直接依赖场景。

真实 ZLM、真实 Python 模型、跨节点运行、压测和前端浏览器回放属于单独验收范围。本文不把它们描述为当前已通过。

## 16. 实施顺序

### A. 契约和依赖冻结

- 冻结 orchestration graph schema、plugin contract projection、node envelope、Python runtime job 和 event payload。
- 在 voglander-service 引入 LiteFlow starter，锁定具体版本并做最小编译和动态 chain POC。
- 记录 LiteFlow API 适配层，避免业务代码散落第三方类型。

### B. 编排控制面

- 新增 orchestration draft/revision/contract repository 模型。
- 实现 OrchestrationValidator、canonical hash 和 OrchestrationCompiler。
- 只开放串行链和固定节点 kind。复杂 graph kind 先给出稳定拒绝码。

### C. Runtime 数据面

- 新增 VISION_PIPELINE Handler 和 tb_vision_pipeline_task、tb_vision_pipeline_state。
- 接入设备/通道、ZLM snapshot、图像资产、CacheService、BlobStore 和 LiteFlow node adapters。
- 实现 frame loop、heartbeat、pause/resume/cancel、lease fencing、frame TTL、retention worker 和 latest frame 指针。

### D. Python 实时 worker

- 在现有 runtime runner 上增加受控 job transport。
- 首先接入一个 CPU yolo.person bundle，完成 manifest output schema、AssetReadClient、长驻模型加载和资源上限。
- 不支持时明确返回 worker unavailable，不降级到宿主解释器。

### E. Event reporter 和回放

- 实现 schema 驱动的 state path、value mapping、baseline 和 transition CAS。
- 复用 plugin event store、outbox 和死信处理，接入事件查询和 SSE。事件标准字段使用 imageAssetRef。
- 以模拟设备素材完成 无人 → 有人 → 无人 的完整闭环验收。

## 17. 设计风险和待冻结项

1. **LiteFlow 版本和 API**。本文确认了选型方向，尚未在当前候选上锁定 Maven 版本，也没有完成动态 chain 性能测试。正式实现前需要一个只含四个内置节点的 POC。
2. **长生命周期 Handler 的线程占用**。首期一个机位对应一个持续执行，会占用一个有界任务 worker。它适合当前模拟设备调试和小规模首期。规模扩大时应把 frame loop 改成共享调度器，保留同一 graph、node 和 event contract。
3. **Python 实时 runner 尚未完成**。当前仓库的 runner 主要验证离线制品和 CPU 自检。实时 UDS job、worker 回收和资源监控属于本设计的实现范围，当前不能把离线自检当成实时推理证据。
4. **截图、资产处理、资产读取、YOLO 执行重试参数和普通帧 TTL 默认值**。截图失败、资产处理失败、READY 资产读取失败和 YOLO 暂时性执行失败的有限重试次数、单次超时和退避策略尚未单独冻结。资产处理重试必须复用同一截图载荷，资产读取重试和 YOLO 重试不能隐式重新调用 ZLM。文档示例使用 900 秒作为开发建议，正式值需要结合存储容量和现场回放需求冻结。事件证据的长期策略也需要产品确认永久保留或长期保留期限。
5. **外部事件协议**。首期只实现平台 outbox。HTTP、MQTT、国标扩展或其他协议需要分别定义鉴权、重试、顺序和失败补偿，不直接塞进 frame 事务。
6. **Java 外部包加载**。首期 JAVA executor 先覆盖平台内置节点，外部 JAR 的隔离、签名和生命周期暂不开放。若后续需要外部 Java 包，可在不改变 graph 和 node contract 的前提下评估 PF4J 或同类 classloader 方案。
7. **Provider 与多 Worker 部署**。第一阶段默认 LocalCacheProvider、LocalBlobStore 和 SQLite 单节点。切换 Redis、MinIO、S3 或多 Worker 前，需要验证 provider 切换期间的 blobHandle 生命周期、数据库 fencing 和共享存储一致性。
8. **插件版本生命周期**。已发布版本的废弃、任务继续运行和新编排阻断需要在插件注册、编排发布和任务创建三个入口保持同一校验规则。

## 18. 参考资料

- [LiteFlow 组件编排文档](https://liteflow.cc/pages/5816c5/)
- [LiteFlow Python 脚本引擎文档](https://liteflow.cc/pages/114982/)
- [Voglander 业务长任务引擎设计](../../../openspec/changes/add-durable-business-task-engine/design.md)
- [Voglander Python 视觉插件运行时计划](../plans/2026-12-08-vision-python-plugin-runtime.md)
- [Voglander Python 插件注册与发布](../../architecture/vision-plugin-registry-phase-1.md)
- [Voglander Python 插件制品接收](../../architecture/vision-plugin-intake-p2.md)
- [Voglander 图像资产与采集基础能力设计](2026-07-14-voglander-image-asset-collection-design.md)
- [Voglander 模块边界与业务运行规则](../../architecture/boundaries.md)

本文是后端 Runtime 设计文档，不代表代码已经实现、LiteFlow 依赖已经安装或真实设备、真实模型和跨节点运行已经验收。
