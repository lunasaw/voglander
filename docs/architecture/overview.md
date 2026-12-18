# Voglander 当前架构梳理

[模块边界与四种关系](boundaries.md) · [统一开发规范](../development/README.md)

> 生成日期：2026-06-29  
> 代码基线为成文时的工作区源码与根 [pom.xml](../../pom.xml)。依赖版本请以目标分支为准。
> 成文时的技术基线为 Spring Boot 3.5.3 / Java 17 / MyBatis-Plus 3.5.5 / sip-gateway 1.8.6 / ZLM starter 1.0.11

[文档总览](../README.md) · [专题架构](README.md) · [1.0.7 历史架构图](../readme-assets/architecture-1.0.7.png)

## 阅读导航

先看 [Maven 模块关系图](#maven-模块关系)和[分层职责](#分层职责)，再按业务入口查看时序图。

[设备入站事件](#设备入站事件链路) · [平台出站命令](#平台出站命令链路) · [直播建流](#直播建流链路) · [SSE 实时推送](#sse-实时推送链路) · [业务长任务](#业务长任务内核分层) · [源码入口](#重点源码入口)

## 架构定位

Voglander 是一个以视频设备接入和媒体流编排为核心的后端平台。整体采用多模块 Maven 工程，运行入口集中在 `voglander-web`，核心能力由 `service / manager / integration / repository` 分层承载。

关键能力可以归纳为四条主线：

| 主线 | 入口 | 核心组件 | 结果 |
| --- | --- | --- | --- |
| 设备入站事件 | GB28181 SIP 网关回调 | `VoglanderBusinessNotifier` → `ShardDispatcher` → `InboundEventDispatcher` → `Gb28181ProtocolHandler` | 注册、心跳、目录、告警、会话状态落库 |
| 平台出站命令 | REST 或业务服务 | `DeviceAgreementService` → `GbDeviceCommandService` → `VoglanderServer*Command` | PTZ、目录查询、INVITE、BYE、配置等 SIP 指令下发 |
| 直播建流 | `/api/v1/live/start` | `MediaPlayService` → `MediaProtocolRouter` → `Gb28181MediaProtocolHandler` → ZLM | 开 RTP 端口、发 INVITE、等待 Hook、返回播放地址 |
| 实时推送 | 领域事件 / Hook / 协议事件 | `SseEventBus` → Redis Pub/Sub → `SseController` | 跨节点实时推送设备、直播、告警、会话事件 |

## Maven 模块关系

```mermaid
flowchart TB
    common["voglander-common\n常量 / 枚举 / 异常 / 工具"]
    client["voglander-client\n接口契约 / DTO / QO / DeviceEvent"]
    repository["voglander-repository\nDO / Mapper / RedisCache / Lock"]
    manager["voglander-manager\nManager 模板 / 业务编排 / 事件分片 / 节点路由"]
    integration["voglander-integration\nGB28181 / ZLM / EasyExcel / Wrapper"]
    service["voglander-service\n领域服务 / 协议路由 / 直播编排 / SSE"]
    web["voglander-web\nController / Filter / 启动类 / 测试集中地"]
    test["voglander-test\n测试配置"]
    coverage["voglander-coverage-report\nJaCoCo 聚合报告"]

    common --> repository
    common --> integration
    client --> integration
    common --> service
    client --> service
    common --> client
    client --> repository
    repository --> manager
    manager --> integration
    manager --> service
    integration --> service
    service --> web
    integration --> web
    web --> test
    common --> coverage
    client --> coverage
    repository --> coverage
    manager --> coverage
    integration --> coverage
    service --> coverage
    web --> coverage
```

> 注：这里按“被依赖 → 依赖方”的方向画，表达上层依赖下层；实际业务回调中 `integration` 会调用 `manager` 完成状态落库。

## 业务长任务内核分层

业务长任务采用“稳定契约向下、持久化与编排向上”的模块边界：

| 模块 | 任务职责 | 禁止事项 |
| --- | --- | --- |
| `voglander-common` | 稳定状态/事件/能力码、错误码、常量 | 不依赖 Spring 任务实现或领域 Handler |
| `voglander-client` | `LongTaskHandler`、执行上下文、创建/结果/重试/补偿契约 | 不依赖 Repository、Manager、Service、Web 或具体领域 Handler |
| `voglander-repository` | 任务/执行/事件 DO、Mapper、条件 SQL、迁移 | 不解析领域 payload，不调用 Handler |
| `voglander-manager` | DTO/Assembler、状态条件更新、完成事务 | 不执行外部 I/O |
| `voglander-service` | Handler 注册、创建、调度、分发、Worker、租约恢复 | 不绕过 Manager 直接推进任务事实 |
| `voglander-web` | 统一查询/控制 API、权限、时间与 VO 转换 | 不提供任意 `taskType + payload` 创建入口 |

领域服务在完成自身校验和授权后调用内部创建 API，并以 `LongTaskHandler` 接入执行。领域结果可以通过同数据源、幂等的 completion participant 参与核心完成事务；网络、文件和媒体 I/O 必须在事务外完成，并提供幂等补偿。

节点心跳、SSE 心跳、会话回收、缓存清理、SIP/GB28181 续订等技术调度器不属于业务任务。它们显式标注 `@TechnicalScheduler`，继续由应用级 `@EnableScheduling` 或协议组件自身调度，不能依赖 `voglander.task.*` 开关、核心三表或业务任务 Worker。

## 分层职责

| 层 | 模块 | 主要职责 | 关键约束 |
| --- | --- | --- | --- |
| Web | `voglander-web` | REST 入口、参数校验、Req/VO 转换、SSE 订阅、过滤器/拦截器 | 新增普通 JSON 接口使用 Req、VO 与 AjaxResult，存量及流式接口按 API-01 |
| Service | `voglander-service` | 领域编排、直播建流、协议服务路由、SSE 总线、流业务 | 跨域编排归领域 Service，同库不变量交 Manager，外部适配交 Integration |
| Manager | `voglander-manager` | 业务模板方法、DTO/DO 转换、多服务协调、事件分片、节点亲和路由 | 对外 DTO，统一缓存清理和模板入口 |
| Repository | `voglander-repository` | DO、Mapper、MyBatis-Plus、Redis 缓存、分布式锁 | 单对象缓存优先放 Repository，复杂编排不上移到 Mapper |
| Integration | `voglander-integration` | GB28181、ZLM、EasyExcel 等外部系统包装 | 只做外部系统适配、校验、异常包装，业务状态交给 Manager/Service |
| Common/Client | `voglander-common` / `voglander-client` | 跨层契约、事件模型、DTO/QO、常量枚举、异常 | 保持协议无关和依赖底层化 |

## 设备入站事件链路

```mermaid
sequenceDiagram
    participant Dev as GB28181 设备/下级平台
    participant GW as sip-gateway
    participant Notifier as VoglanderBusinessNotifier
    participant Shard as ShardDispatcher
    participant Dispatcher as InboundEventDispatcher
    participant Handler as Gb28181ProtocolHandler
    participant Manager as Device/Channel/Session Manager
    participant DB as MySQL/SQLite + Redis
    participant SSE as SseEventBus

    Dev->>GW: REGISTER / NOTIFY / RESPONSE / Session Event
    GW->>Notifier: GatewayEvent(type=gb28181.Group.Name)
    Notifier->>Notifier: 轻量翻译为 DeviceEvent
    Notifier->>Shard: 按 deviceId/callId 哈希入 16 分片
    Shard->>Dispatcher: 同设备串行消费
    Dispatcher->>Handler: 按 protocol=gb28181 路由
    Handler->>Manager: 注册、目录、告警、会话状态处理
    Manager->>DB: 落库 / 缓存清理 / 路由续期
    Handler->>SSE: 发布 device.* / session.* / alarm.*
```

### 入站链路设计点

- `VoglanderBusinessNotifier` 是接入 `sip-gateway` 业务层的统一入口，使用 `@Async("sipNotifierExecutor")` 避免阻塞 SIP 线程。
- `ShardDispatcher` 默认 16 分片，按 `deviceId` 优先、`correlationId/callId` 兜底，保证同设备/同会话事件串行。
- `InboundEventDispatcher` 只按 `protocol` 路由，新增协议只需增加 `ProtocolEventHandler` 实现。
- `Gb28181ProtocolHandler` 内部再按 `group/name` 处理生命周期、通知、响应、会话事件。

## 平台出站命令链路

```mermaid
flowchart LR
    Web["Web Controller\nPTZ / DeviceCmd / Live / Playback"]
    Service["DeviceAgreementService\n纯协议 type → DeviceCommandService"]
    GbSvc["GbDeviceCommandService\nGB28181 命令门面"]
    Commands["VoglanderServer*Command\nDevice / PTZ / Media / Config / Record / Alarm"]
    Sender["ServerCommandSender\nCommand Envelope"]
    Device["GB28181 设备"]
    Session["MediaSessionManager\ncallId / streamId 会话"]

    Web --> Service --> GbSvc --> Commands --> Sender --> Device
    GbSvc --> Session
```

### 出站链路设计点

- `DeviceAgreementService` 构造期收集所有 `DeviceCommandService`，按纯协议 type 建路由表，不再硬编码协议分支。
- `GbDeviceCommandService` 承接 GB28181 门面，负责前端 PTZ 词表翻译、播放/回放/配置/查询等命令委托。
- 媒体类命令通过 `VoglanderServerMediaCommand` 发 INVITE/BYE，并通过 `MediaSessionManager` 维护 `callId` 会话状态。

## 直播建流链路

```mermaid
sequenceDiagram
    participant FE as 前端播放器
    participant Web as LivePlayController
    participant Play as MediaPlayServiceImpl
    participant Router as MediaProtocolRouter
    participant GbHandler as Gb28181MediaProtocolHandler
    participant ZLM as ZLMediaKit
    participant Device as GB28181 设备
    participant Hook as VoglanderZlmHookServiceImpl
    participant Registry as LiveStreamRegistry / Redis

    FE->>Web: startLive(deviceId, channelId)
    Web->>Play: startLive(dto)
    Play->>Registry: 分布式锁 + 复用 ACTIVE 会话
    Play->>Router: resolveForDevice(deviceId)
    Router-->>Play: GB28181 MediaProtocolHandler
    Play->>GbHandler: establish(context)
    GbHandler->>ZLM: openRtpServer(streamId)
    GbHandler->>Device: INVITE(deviceId/channelId, sdpIp, rtpPort)
    Device->>ZLM: RTP 推流
    ZLM->>Hook: onStreamChanged(regist=true)
    Hook->>Registry: StreamReadyEvent 唤醒 future
    Play->>ZLM: 获取 PlayUrl
    Play->>Registry: 写会话 + 引用计数 + TTL
    Play-->>FE: flv/hls/rtsp 等播放地址
```

### 直播链路设计点

- 直播经协议路由。回放仍有具体 GB 实现判断（V30），不能照搬。
- `MediaProtocolRouter` 按设备协议选择 `MediaProtocolHandler`，目前落地 `Gb28181MediaProtocolHandler`。
- GB28181 建流模型是“ZLM 先开 RTP 端口，平台再发 INVITE，让设备向 ZLM 推 RTP”。
- ZLM `onStreamChanged` Hook 负责唤醒首播等待 future，并同步 stream/session 状态。
- `LiveStreamRegistry` 与 Redis 负责多路复用、引用计数、保活、延迟回收。

## SSE 实时推送链路

```mermaid
flowchart LR
    Domain["领域事件\nStreamReady / StreamOffline / Alarm / SseRelay"]
    Listener["@EventListener\nLiveStreamEventListener / SseRelayListener"]
    Bus["RedisBackedSseEventBus"]
    Redis["Redis Pub/Sub\nsse:broadcast"]
    Controller["SseController\n/api/v1/stream/events"]
    Browser["浏览器 EventSource"]

    Domain --> Listener --> Bus
    Bus --> Redis --> Bus
    Bus --> Controller --> Browser
```

### SSE 设计点

- 浏览器通过一条 `EventSource` 长连接订阅多个 topic。
- `RedisBackedSseEventBus` 本地直发 + Redis 广播，支持多节点扇出。
- `originId` 防止本节点 Redis 回环重复投递。
- 15s 心跳维持连接，连接异常自动回收。

## 数据与状态

| 状态类型 | 位置 | 说明 |
| --- | --- | --- |
| 设备/通道/会话/菜单/权限 | MySQL / SQLite | MyBatis-Plus 基础 CRUD，开发默认 SQLite，生产可切 MySQL |
| 单对象缓存 | Redis + `@Cached` | Repository 层单对象 DB 查询缓存 |
| 分布式锁 | RedisLockUtil | 直播首播、关流去重、关键并发流程 |
| INVITE 上下文 | `RedisInviteContextStore` | 多节点时以 `sip:invite:ctx:{callId}` 支撑回包路由 |
| 直播运行态 | `LiveStreamRegistry` + Redis | streamId 会话、引用计数、future、TTL、pending close |
| 设备节点亲和 | Redis `dev:node:*` / `node:alive:*` | 支持多节点命令转发和节点存活判断 |

## 架构原则

1. **分层边界清晰**：Web 只做协议适配和展示模型转换；Manager 负责编排；Repository 负责持久化；Integration 负责外部系统包装。
2. **协议扩展走 SPI**：入站通过 `ProtocolEventHandler`，出站通过 `DeviceCommandService`，媒体通过 `MediaProtocolHandler`。
3. **同设备事件串行**：入站事件分片避免 SIP 线程阻塞，同时保证同设备状态变更顺序。
4. **会话以 `callId` 为核心**：GB28181 INVITE、ACK、BYE、MediaStatus 事件围绕 `MediaSessionManager` 更新状态机。
5. **实时状态事件化**：ZLM Hook、协议事件、业务事件统一转 SSE，实现前端毫秒级感知。
6. **缓存一致性集中处理**：Manager 模板入口统一做校验、日志和缓存清理，避免散落 DB 操作。

## 重点源码入口

| 领域 | 模块 | 入口文件 |
| --- | --- | --- |
| 应用启动 | `voglander-web` | [`ApplicationWeb.java`](../../voglander-web/src/main/java/io/github/lunasaw/voglander/web/ApplicationWeb.java) |
| 入站统一回调 | `voglander-integration` | [`VoglanderBusinessNotifier.java`](../../voglander-integration/src/main/java/io/github/lunasaw/voglander/intergration/wrapper/gb28181/notifier/VoglanderBusinessNotifier.java) |
| 事件分片 | `voglander-manager` | [`ShardDispatcher.java`](../../voglander-manager/src/main/java/io/github/lunasaw/voglander/manager/event/ShardDispatcher.java) |
| 协议入站路由 | `voglander-manager` | [`InboundEventDispatcher.java`](../../voglander-manager/src/main/java/io/github/lunasaw/voglander/manager/event/InboundEventDispatcher.java) |
| GB28181 事件处理 | `voglander-integration` | [`Gb28181ProtocolHandler.java`](../../voglander-integration/src/main/java/io/github/lunasaw/voglander/intergration/wrapper/gb28181/handler/Gb28181ProtocolHandler.java) |
| 出站协议路由 | `voglander-service` | [`DeviceAgreementService.java`](../../voglander-service/src/main/java/io/github/lunasaw/voglander/service/command/DeviceAgreementService.java) |
| GB28181 命令门面 | `voglander-service` | [`GbDeviceCommandService.java`](../../voglander-service/src/main/java/io/github/lunasaw/voglander/service/command/impl/GbDeviceCommandService.java) |
| 直播编排 | `voglander-service` | [`MediaPlayServiceImpl.java`](../../voglander-service/src/main/java/io/github/lunasaw/voglander/service/live/impl/MediaPlayServiceImpl.java) |
| 媒体协议路由 | `voglander-service` | [`MediaProtocolRouter.java`](../../voglander-service/src/main/java/io/github/lunasaw/voglander/service/live/protocol/MediaProtocolRouter.java) |
| GB28181 建流处理 | `voglander-service` | [`Gb28181MediaProtocolHandler.java`](../../voglander-service/src/main/java/io/github/lunasaw/voglander/service/live/protocol/impl/Gb28181MediaProtocolHandler.java) |
| ZLM Hook | `voglander-integration` | [`VoglanderZlmHookServiceImpl.java`](../../voglander-integration/src/main/java/io/github/lunasaw/voglander/intergration/wrapper/zlm/impl/VoglanderZlmHookServiceImpl.java) |
| SSE 总线 | `voglander-service` | [`RedisBackedSseEventBus.java`](../../voglander-service/src/main/java/io/github/lunasaw/voglander/service/sse/RedisBackedSseEventBus.java) |
| SSE 入口 | `voglander-web` | [`SseController.java`](../../voglander-web/src/main/java/io/github/lunasaw/voglander/web/api/sse/controller/SseController.java) |
| 节点亲和路由 | `voglander-manager` | [`DeviceNodeRouteService.java`](../../voglander-manager/src/main/java/io/github/lunasaw/voglander/manager/routing/DeviceNodeRouteService.java) |
