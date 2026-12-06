# RFC：天眼 V11 产品化技术方案

- 状态：提议，待前后端联合评审。此 PR 只有方案，不启用功能、不做数据库迁移、不改主干。
- 产品基线：V11 本地 HTML。地图优先；左侧搜索／区域／图层／跟踪，无顶栏；右上按需打开证据；底部可收起时间轨。
- 代码盘点基线：后端 [voglander dev @ `6866b151`](https://github.com/lunasaw/voglander/tree/6866b15183820cb6f473650593637e7699bf11fd)；前端 [voglander-vben-frontend dev @ `d4a70979`](https://github.com/lunasaw/voglander-vben-frontend/tree/d4a709793e9f1de17d3bfd3c6a9469d817be677b)（同时核对两仓 `refs/heads/dev`）。已有能力为源码盘点，不把未合并 PR 或旧报告计为此功能已验收。
- 术语：本文明确区分**已存在的可复用能力、正式产品缺口、建议的新契约**。原型 DOM、本地模拟数据和凭据都不进入产品仓库。

## 1. 目标、边界与上线分层

目标是把「选择区域 → 看见事件 → 启动任务 → 复核机位证据 → 回看并停止」做成可验收闭环。原型中的人员、车牌是演练对象；第一阶段只使用合成人员、合成车牌和登记的演练机位。正式接入可先提供已授权固定机位的**非身份事件**（设备异常、道路事件等），不把普通人形检测包装成识别某个人。跨机位真人关联、真实车牌查询、任意区域无限时监视和向外部传输敏感坐标不在本 RFC 交付范围；如需扩大范围，另行做权限、用途、保留期和数据流评审，默认关闭。

验收顺序：先真实产品路由＋确定性演练数据；再授权事件源、证据和回放；最后独立的规模及发布验收。后端级联、区域租约、设备互通或生产画质的旧报告不替代本功能验收；本文档合并也不意味着业务可上线。

## 2. 双仓现状和补齐项

| 领域 | 后端 dev 已有 | 前端 dev 已有 | 还需补齐 |
| --- | --- | --- | --- |
| 工作台与范围 | [DeviceMapController](https://github.com/lunasaw/voglander/blob/6866b15183820cb6f473650593637e7699bf11fd/voglander-web/src/main/java/io/github/lunasaw/voglander/web/api/device/map/DeviceMapController.java#L59-L98) 已提供设备位置和历史读取；当前设备列表有管理条件、500 条与设备 ID 规则，不能当任意协议/机位的区域查询。 | [设备地图](https://github.com/lunasaw/voglander-vben-frontend/blob/d4a709793e9f1de17d3bfd3c6a9469d817be677b/apps/web-antd/src/views/device/map/index.vue#L153-L231) 有设备点位、识别详情和位置回看；任务页已有地图和降级。 | 多协议通道→机位地理目录、行政区编码/层级/授权裁剪、服务端版本化邻接、事件区域聚合；前台独立地图入口、3–5 卡总览、按范围搜索和邻区锁定。 |
| 任务与运行时 | [VisionTaskController](https://github.com/lunasaw/voglander/blob/6866b15183820cb6f473650593637e7699bf11fd/voglander-web/src/main/java/io/github/lunasaw/voglander/web/api/vision/VisionTaskController.java#L20-L140) 已有带幂等键的创建、停止、批次和游标；但控制器只向内置管理员开放且 owner 固定为 `"1"`。[VisionTaskCommands](https://github.com/lunasaw/voglander/blob/6866b15183820cb6f473650593637e7699bf11fd/voglander-service/src/main/java/io/github/lunasaw/voglander/service/vision/VisionTaskCommands.java#L71-L91)、[VisionTaskTemplate](https://github.com/lunasaw/voglander/blob/6866b15183820cb6f473650593637e7699bf11fd/voglander-service/src/main/java/io/github/lunasaw/voglander/service/vision/VisionTaskTemplate.java#L28-L69) 使用有限时长（最多 8 小时），仅普通人形与注册合成样本，非车牌或真人身份。 | [演练任务页](https://github.com/lunasaw/voglander-vben-frontend/blob/d4a709793e9f1de17d3bfd3c6a9469d817be677b/apps/web-antd/src/views/vision/synthetic/tasks.vue#L364-L407) 有实时／批次／归档模式、显式通道与采样窗、幂等创建/停止。 | 复用已有业务调度与租约，增加固定区域快照、可停止的父任务/有限运行窗、真实授权主体，分离人员/车辆演练；不能直接将现有 duration 改空。 |
| 观测与实时 | [VisionEventStore](https://github.com/lunasaw/voglander/blob/6866b15183820cb6f473650593637e7699bf11fd/voglander-repository/src/main/java/io/github/lunasaw/voglander/repository/vision/VisionEventStore.java#L24-L82) 事务提交批次及证据命中；缺测/失败依附执行结果，不是正式时间轴事实。[RedisBackedSseEventBus](https://github.com/lunasaw/voglander/blob/6866b15183820cb6f473650593637e7699bf11fd/voglander-service/src/main/java/io/github/lunasaw/voglander/service/sse/RedisBackedSseEventBus.java#L120-L147) 是发布/订阅，不提供持久重播。 | [时间轴投影](https://github.com/lunasaw/voglander-vben-frontend/blob/d4a709793e9f1de17d3bfd3c6a9469d817be677b/apps/web-antd/src/views/vision/synthetic/task-timeline.ts) 有稳定排序/去重、部分缺测投影、合成样本机位段；[事件和历史页](https://github.com/lunasaw/voglander-vben-frontend/blob/d4a709793e9f1de17d3bfd3c6a9469d817be677b/apps/web-antd/src/views/vision/synthetic/tasks.vue#L270-L358) 已能翻历史、固定回看时的媒体。 | 类型化无命中/无数据/错误；持久增量与权限游标；现有「离开视野」文案不可直接作为事实。前端重做可收起横轴、回看新增计数、每机位留图和一键恢复实时。 |
| 路线 | [AmapProxyController](https://github.com/lunasaw/voglander/blob/6866b15183820cb6f473650593637e7699bf11fd/voglander-web/src/main/java/io/github/lunasaw/voglander/web/api/device/map/AmapProxyController.java#L33-L61) 已限制同源代理、主机与路径，并在服务侧处理秘密；目前允许步行，不表示已提供驾车和行政区功能。 | [高德加载器](https://github.com/lunasaw/voglander-vben-frontend/blob/d4a709793e9f1de17d3bfd3c6a9469d817be677b/apps/web-antd/src/views/device/map/amap.ts#L39-L68) 走公开 Web Key 和同源 `/_AMapService`；[步行路线](https://github.com/lunasaw/voglander-vben-frontend/blob/d4a709793e9f1de17d3bfd3c6a9469d817be677b/apps/web-antd/src/views/vision/synthetic/event-walking-route.ts)、[路线请求调度](https://github.com/lunasaw/voglander-vben-frontend/blob/d4a709793e9f1de17d3bfd3c6a9469d817be677b/apps/web-antd/src/views/vision/synthetic/route-work.ts) 已有有向缓存、并发限制和忽略旧回包。 | 在现有适配能力上加按目标类型的步行/驾车和行政区路径白名单；按模式及方向隔离，缓存遵循许可，坐标/密钥不滥用；ONVIF/GB 与任务层无关的回看功能不在此 PR 改动。 |
| 证据与媒体 | [VisionEvidence](https://github.com/lunasaw/voglander/blob/6866b15183820cb6f473650593637e7699bf11fd/voglander-web/src/main/java/io/github/lunasaw/voglander/web/api/vision/VisionEvidence.java#L31-L91) 已提供受保护的素材入口而非成熟的范围播放代理；现有任务 event preview 是**实时** WebRTC。[PlaybackController](https://github.com/lunasaw/voglander/blob/6866b15183820cb6f473650593637e7699bf11fd/voglander-web/src/main/java/io/github/lunasaw/voglander/web/api/live/controller/PlaybackController.java#L26-L70) 与 [CloudRecordingController](https://github.com/lunasaw/voglander/blob/6866b15183820cb6f473650593637e7699bf11fd/voglander-web/src/main/java/io/github/lunasaw/voglander/web/api/live/controller/CloudRecordingController.java#L26-L79) 有录像/回放与访问授权基元。 | [媒体操作](https://github.com/lunasaw/voglander-vben-frontend/blob/d4a709793e9f1de17d3bfd3c6a9469d817be677b/apps/web-antd/src/views/vision/synthetic/tasks.vue#L211-L228) 已分开受保护的截图/短片和实时入口；现有实时预览限制不能据此宣称 ONVIF 同等能力。 | 统一设备范围、观测时刻和证据 ID；按资源签发、到期与范围读取。原录像、云录像短片、现场直播严格区分，证据无录像不回落直播。 |

现有历史方案：[合成跟踪任务及地图](https://github.com/lunasaw/voglander/blob/6866b15183820cb6f473650593637e7699bf11fd/docs/superpowers/plans/2026-12-03-vision-task-event-map.md)。本 RFC 扩展该基础，不另造任务调度器，也不改造 ONVIF/GB 协议栈。

## 3. 架构与边界

```mermaid
flowchart LR
  A["授权设备／演练源"] --> B["现有抽帧／事件或分析接入"]
  B --> C["事件归一化、去重、授权范围绑定"]
  C --> D["事件／观测／证据元数据与 Outbox"]
  D --> E["列表、聚合、任务快照、增量流"]
  D --> F["证据对象存储／现有录像适配"]
  E --> U["Vben 天眼前台"]
  U --> F
  U --> G["行政区和地图路由适配"]
  G --> H["高德：底图／步行／驾车"]
  T["任务控制、租约与配额"] --> B
  T --> D
```

- **采集与任务解耦**：同一授权机位同一采样窗按部署许可复用一张帧；产品任务订阅结果，不为每个浏览器或任务单独开启全量解码。调度先校验租约、配额、允许设备和时间窗。禁用或降级时只报告能力状态，不借直播补历史证据。
- **事件与证据解耦**：持久事件先落元数据；素材异步补齐，可显示待归档、仅有截图、不可用、已过期。业务库不存视频二进制，列表与 SSE 不内联媒体，也不下发 RTSP 或存储源地址。
- **拓扑与授权解耦**：行政区是筛选和展示维度，不授予设备权限。地图跳到邻区只改工作台视角，不修改现有跟踪任务的目标、监看范围或采样资源。
- **可插拔边界**：事件入口与推理插件通过稳定的数据契约对接；地图厂商通过行政区、底图和路线适配；现有媒体能力提供证据回放。先模块化在现有服务中，不强制新建微服务、独立搜索集群或新消息基础设施。
- **存储决策**：权威事件、观测、行政区和机位归属写现有业务 SQL 库（SQLite 单机轻量，MySQL/InnoDB 与 PostgreSQL 生产）；用同库已发布 Feed 做断线补发，Redis 复用现有通知和可重建缓存；截图/短片走对象存储。底图继续用高德，Redis GEO 如实测有需要仅作为点位候选，不负责行政归属和邻接。[完整存储设计、索引、键与验收](tianyan-v11-storage.md)。

## 4. 后端正式能力

### 4.1 范围、事件与机位

1. **行政区主数据**：`regionCode, parentCode, level, label, version, status, centroid, bbox`。省／市／区县逐级下钻；直辖市消除「市辖区」占位层，保留源编码映射。采用明确许可的版本化行政区数据，支持编码变更历史；高德可做在线查询，不把官方离线查询表当应用缓存。邻接单独版本化，按拓扑或显式审定关系定义，不能用最近中心点替代。设备无位置或归属冲突时进管理待补充列表，不落到默认城市。
2. **机位绑定**：稳定引用 `protocol + deviceId + channelId`，再映射工作台 `cameraId`；设备删除保留证据历史中的映射快照。记录 `coordinateType`、位置来源、更新时间和校验状态，避免重复坐标转换；对外只给有权限、可公开展示的坐标。如果设备归属变更，历史事件读取旧快照，新事件使用新绑定。
3. **统一事件**：`eventId, source, sourceEventId, kind, severity, cameraId, regionCode, observedAt, ingestedAt, status, evidenceRefs, revision`。落库全用 UTC、输出 ISO 8601，显示按操作者时区。设来源幂等键；晚到事件插入原发生时间，实时推送按提交序号传输。断流、采样未执行、已采样无匹配、置信度不足是不同状态；没有画面不是离开现场。计数、区域聚合和列表统一使用同一授权与过滤器。
4. **查询**：从数据库范围／时间复合索引与游标起步。全国／省级聚合和城市／区级机位分层；视窗请求有边界、时间和条数上限。搜索支持名称、区域、事件类型和演练任务号，不把原始标识写入搜索引擎、URL、访问日志或遥测；越权结果、聚合数和提示均不可见。

### 4.2 跟踪任务、观测和持久化

- 任务：`taskId, namespace, actorId, ownerId, targetType, targetRef, resolvedScope, scopeVersion, policyVersion, state, startedAt, stoppedAt, revision`。创建时固定当前选区及当时有效权限，地图浏览区切换不能扩大任务。重复创建以调用主体 + 操作幂等键合并；相同键而请求体不同返回 409；目标相同但区域不同是独立任务。目标引用是演练目录 ID，不把它传给地图厂商。
- 复用已有业务任务调度与 [BizTaskCompletionManager](https://github.com/lunasaw/voglander/blob/6866b15183820cb6f473650593637e7699bf11fd/voglander-manager/src/main/java/io/github/lunasaw/voglander/manager/manager/BizTaskCompletionManager.java#L65-L118) 的计划数约束。父任务可显式停止；子运行窗使用现有有限计划（满足 ≤8 小时、≤10,000 次尝试等约束）、租约续期与配额核对。不要用无限计划数穿透既有执行器。
- 状态：`STARTING → RUNNING → STOPPING → STOPPED`，从运行或启动可进 `FAILED / POLICY_REVOKED`，恢复需要重新授权；终态不接纳新的观察结果。停任务立即阻断新采样，再回收资源；允许导出脱敏状态与测试证据，不默认导出个人素材。任务仅在授权、配额、监看租约均有效时运行；**演练 UI 不必显示倒计时**，真实授权数据场景不允许以此等同永不复核。
- 观测：`observationId, taskId, cameraId?, observedAt, receivedAt, observationKind, evidenceId?, sequence, revision`。类型至少 `HIT, NO_MATCH, SOURCE_GAP, PENDING_VERIFICATION`。同机位的连续命中由读模型合并为区间和次数，原始记录保留至期限；同一机位的最新凭据与全任务最新凭据分别维护。重启时由持久状态和租约续作；旧 worker 使用 fencing 版本，停任务后即使迟到也不能写回命中。
- 证据：`evidenceId, observationId, cameraId, captureAt, availableFrom, availableTo, mediaKind, state, retentionUntil`。截图以私有对象保留，录像通过云端或设备侧既有接口映射到机位和 UTC 时间；二者非同一事件源时不强行关联。按证据做权限检查，短期签名访问，Range 依据证据类型能力返回（不延续大文件整段转成 byte[] 的做法）；审计签发、访问和删除。录像过期仍能展示元数据，但不回落到实时流。
- 最小新增持久表/读模型候选：`ty_region / ty_region_neighbor / ty_camera_region`、`ty_event / ty_track_task / ty_observation / ty_evidence / ty_outbox`。评审时优先复用既有表或对象存储引用；避免维护两份证据副本。约束：观察记录和 Outbox 同事务；唯一键覆盖归一来源标识与任务幂等键；查询索引至少包含范围、机位、观察时间和游标。可演练环境支持 SQLite；生产 SQL 方言对齐既有迁移策略，先做迁移/回滚验证。

### 4.3 地图和路线分工

- 地图加载失败仍保留列表、已有证据和任务控制，区分未配置、额度限制、网络故障；不画自制地图冒充在线底图。前端域名限制的地图 Web Key 与服务侧安全密钥分离，生产安全密钥留在服务端受限代理或部署秘密配置；原型文件密钥不能复用或提交。代理限定厂商域名、端点、入参、超时和配额。生产路线服务使用相应服务端凭据；后端只代理允许公开的模拟／经批准的坐标，不发送车牌、人员标识、设备 ID 或鉴权头。
- 路线请求由**两个已确认、不同机位的命中**触发。车辆 → 驾车；人员演练 → 步行；返程使用新的有向起终点（C→A ≠ A→C）；缓存如获许可，按厂商、模式、有向坐标、策略版本隔离。结果明确标为 `REFERENCE`，配合证据卡、方向箭头和模式标签；不根据路线猜失联位置，失败／未开通时不画直连，也不把步行回落为驾车。路线服务不可达不阻止命中、存证、停止和回看。
- 可核对：[高德行政区查询](https://lbs.amap.com/api/javascript-api-v2/guide/services/district-search)、[高德下载说明](https://lbs.amap.com/api/webservice/download)、[高德 JS API 规划路线](https://lbs.amap.com/api/javascript-api-v2/guide/services/navigation)。

## 5. 前后端契约草案

下列是拟议资源，不代表仓库已有 URL。评审选定前缀后落 OpenAPI + SSE schema，先出生成的 TS 类型和稳定契约夹具；统一使用平台现有鉴权和响应封装，不另造登录。

| 端点 | 语义 |
| --- | --- |
| `GET /api/tianyan/v1/capabilities` | 返回功能开关、路线模式、证据与回放类型、区域字典版本和查询上限；不可用给明确原因。 |
| `GET /api/tianyan/v1/regions?parentCode=&query=&cursor=` | 本级名称／编码筛选、子级信息与版本；邻接以授权后的单独查询返回。 |
| `GET /api/tianyan/v1/events?scope=&bbox=&from=&to=&kind=&q=&cursor=` | 事件/区域聚合、总数语义和带截止点的游标；同一过滤条件的各页共享快照截止点。 |
| `POST /api/tianyan/v1/tasks` | `Idempotency-Key`；`targetType,targetRef,scopeCode,scopeVersion`；返回解析后的固定范围与任务修订。 |
| `GET /api/tianyan/v1/tasks/{taskId}` | 状态快照、采集运行状态、各机位末次命中引用、最新全局命中、增量截止点。 |
| `GET /api/tianyan/v1/tasks/{taskId}/observations?before=&limit=` | 有游标的时间轴；查询结果不受地图自动切换影响。 |
| `POST /api/tianyan/v1/tasks/{taskId}:stop` | 有权限的幂等停止，返回可跟踪的异步状态；不删历史。 |
| `GET /api/tianyan/v1/feed?scope=&after=` | 鉴权的 SSE 增量；消息包括 `event.added`、`observation.upserted`、`task.updated`、`evidence.ready`、`reset`；禁止 token 放 URL。 |
| `POST /api/tianyan/v1/evidence/{evidenceId}:open` | 当前权限检查、审计，返回短期可播链接或明确不可用原因，并带证据 UTC 窗。 |
| `GET /api/tianyan/v1/tasks/{taskId}/legs/{legId}` | 仅任务授权者可读；`mode,status,fromObservationId,toObservationId,referenceOnly`；可用才有路线几何。 |

**一致性**：快照响应携带高水位 `cursor`，订阅从该截止点后补发；按 `eventId + revision` 去重，传输至少一次，允许网络重连和乱序；无权/过滤器或权限修订变化时强制重取而非复用旧游标。断线超出可重播窗先发 `reset`，前端重取快照和最近可见时间窗。明确区分无数据（200 空列表）、只有截图、录像空窗、禁用/授权不足和服务超时。冲突返回 409，配额返回 429，暂不可用 503；跨授权边界不泄露资源是否存在，按平台统一策略返回 403/404。媒体签名必须短有效期；权限撤销停止新签发并清理客户端缓存，已签发残余窗口只允许为短 TTL。

**授权与重连**：现有 [SseDeliveryAuthorizer](https://github.com/lunasaw/voglander/blob/6866b15183820cb6f473650593637e7699bf11fd/voglander-service/src/main/java/io/github/lunasaw/voglander/service/sse/SseDeliveryAuthorizer.java) 的普通 topic 匹配不能代表任务资源级授权；现有 [Lab SSE 客户端](https://github.com/lunasaw/voglander-vben-frontend/blob/d4a709793e9f1de17d3bfd3c6a9469d817be677b/apps/web-antd/src/composables/useSseEvents.ts) 的 URL token 和本地缓冲也不能搬到产品流。订阅、持久补发、实时交付三处复用同一范围谓词，角色变化作废旧游标和活跃订阅；使用鉴权头。事件发生时间与送达时间分开：历史排序使用发生时间＋事件 ID，增量使用范围内提交序号。低可信或漂移时钟保留为异常，不能作轨迹确认或触发邻区。

### 5.1 实时到回看的关键链路

```mermaid
sequenceDiagram
  participant W as 工作台
  participant S as 事件／任务 API
  participant D as 数据库＋Outbox
  participant P as 租约工作进程
  participant E as 证据适配
  W->>S: 创建演练任务（区域、版本、幂等键）
  S->>D: 保存父任务及授权范围
  S-->>W: taskId + snapshot + cursor
  W->>S: 订阅 cursor 之后的已授权增量
  P->>D: 租约有效时提交观测与 Outbox
  S-->>W: observation.upserted
  W->>W: 回看态只增加未读，不更新选中位置
  W->>S: 按 evidenceId 申请证据
  S->>E: 复核范围、机位和 UTC 时间窗
  E-->>W: 签名地址／仅截图／不可用原因
  W->>S: 幂等停止
  S->>D: 更新状态、作废执行租约
```

## 6. 前端交互和拆分

- **入口**：独立天眼前台路由，沿用 Vben 的主题、鉴权、国际化和播放器；不塞回管理概览。地图容器、行政区选择器和搜索为独立组件；区域选择器打开后一次一层，按名称／编码查，不默认全展开。URL 只带非敏感筛选键；目标、证据 token 不放 URL。
- **总览**：地图可缩放、拖拽，视窗查询节流/取消旧请求，层级变更才替换聚合；稳定显示 3–5 张近期截图（空间不足减少），避免互挡；点击打开地图机位和详情，轮换可暂停，不抢选中事件。使用可点击按钮与 `/` 搜索，不抢输入框键盘；加载中、首屏无数据和地图服务错误有分别的状态。
- **邻区**：只对有配置且经授权的期望层级启用。选区／本区最近一次有效新上报启动 60 秒计时；只有白名单邻区的新上报可触发，非邻区、旧事件回放、历史补发和离线重连重放不触发。锁定、回看、弹层、用户拖拽时不自动移动；解除锁定不回放过期跳转。触发后提示从哪里切到哪里，使用可取消平移，遵循系统减少动态效果；保持手动浏览可用。邻区名单由服务下发，不能靠前端内置城市对作为正式行为。
- **跟踪**：入口区分车辆演练（模拟车牌）和人员演练（合成样本 ID）。创建后显示固定范围、机位状态和所用路线模式；停止按钮明确与收起面板不同；刷新后恢复目录与任务快照，不依赖本地计时器生成事件。视图实时不等于采集实时，分别标记连接、采集、证据状态。
- **时间轴**：底部可折叠横轴；青色实心命中、琥珀空心无新命中、红色选中，另用形状/描述区分。连续命中或空档合并显示时间窗和次数；点击历史命中联动地图高亮及右侧证据；点击空档不移动地图，不擦最后截图。回看时仅增加计数，后台继续采集，点「回到最新」才重新跟随。每个机位保留最后一帧，最新醒目，窄屏三卡紧凑；键盘左右切节点、Home/End 到首尾，旧记录按游标按需读。
- **播放器**：点击证据才签发与加载；打开录像从所属 UTC 段播放，截图先展示。离开证据清理播放器、解码和重试；媒体能力不支持时明确提示，不能伪成功。桌宽及 390/412px 下不遮住右上卡片、左侧工具或底部时间轴；标准/卫星/深色样式切换不丢任务。
- **工程拆分**：`MapShell / RegionPicker / EventSearch / RecentBubbles / TrackTaskPanel / TrackRibbon / EvidenceViewer`；地图适配与 SSE 连接独立于组件。把工作台 UI 状态（缩放、锁定、折叠、游标）与领域状态（任务、观测、证据）分离。只维护一个连接或连接池代理多订阅，卸载取消请求；用策略层处理过期响应。大列表/时间轴限窗并增量渲染。

## 7. 安全、容量与运维

| 范畴 | 设计门槛 |
| --- | --- |
| 权限 | 菜单可见≠可读数据；查询/计数/SSE/证据/停止逐层鉴权。任务只能对创建者和授权协作者可见；每条事件先授权再聚合。演练与正式非身份事件数据隔离。 |
| 秘密与媒体 | 服务端密码只用秘密配置；禁止日志、埋点、CI 制品、公开实例出现真实车牌、人员身份、设备内网地址或源视频；证据签发最小范围、短 TTL，存储按角色审计。 |
| 资源 | 设置租户/操作者/机位并发、抽帧和路由预算。容量用「有效机位 × 采样频率」估算推理入口吞吐，不乘浏览器数；例：50 台、5 秒一帧约 10 fps（只是测量起点）。同机位同窗复用采样；背压时先推迟低级别任务，报告降级不丢状态。 |
| 保留与回收 | 每环境配置最小保留期；到期删除对象和访问凭据，审计保留不等于业务素材保留。关停浏览器不停止后台授权任务；停任务须可复查资源回收、撤销租约与过期回收。 |
| 可观测 | 事件入库与推送延迟、断线重连补齐率、来源丢帧、重复率、Outbox 水位、队列/任务积压、媒体首帧/签发失败、跨租户拒绝、配额和过期回收计数；用 correlation ID 串起，不记录敏感内容。 |
| 发布 | 配置缺失时保留入口和「未启用」，默认 feature flag 关闭；迁移采用 expand/contract；回滚先关入口与新任务，再允许已授权工作可控停机，读兼容保留历史。 |

建议演练门槛（评审确认后执行，不是已有结果）：基线 50 路合成机位、2 个并行演练任务、10 名浏览器观察者持续 30 分钟；归一化事件落库→浏览器可见 p95 ≤ 2 秒，区域列表 p95 ≤ 500 ms，采集到可见另含采样等待并单独报告。完整记录帧分辨率、采样频率、机器和依赖、端到端延迟、失败和缺测；提高负载后需另报容量边界，不将信令压测数当媒体或 AI 容量。

## 8. 实现顺序、验收和交付

| 阶段 | 后端 | 前端 | 可验收产出 |
| --- | --- | --- | --- |
| P0 契约与演练 | 固定合成数据源、权限、区域/事件/任务/证据契约，签出测试夹具 | 地图外壳、筛选及空/错误态，合成数据跑通双类型 | OpenAPI/SSE schema；至少两种客户端确定性测试；无真实标识 |
| P1 产品闭环 | 归一化、持久任务、回放/截图引用、授权和增量补齐、幂等与取消 | 区域层级、现场卡、时间轴、锁定/邻区、路由模式分开 | 固定双仓 SHA、生产构建的 Chromium E2E、一份复跑报告 |
| P2 运行验收 | 多来源设备能力、配额、失败恢复、监控和保留策略 | 无服务/权限撤销状态、移动端与键盘、资源回收 | 隔离授权环境测量；无真机/跨区环境则标未验证，不得写全通过 |

已有前端 [任务历史回看烟测](https://github.com/lunasaw/voglander-vben-frontend/blob/d4a709793e9f1de17d3bfd3c6a9469d817be677b/apps/web-antd/tests/vision-timeline-history-smoke.mjs) 与 [前端质量 CI](https://github.com/lunasaw/voglander-vben-frontend/blob/d4a709793e9f1de17d3bfd3c6a9469d817be677b/.github/workflows/voglander-quality.yml) 可扩展；复用后端 [双仓验收 workflow](https://github.com/lunasaw/voglander/blob/6866b15183820cb6f473650593637e7699bf11fd/.github/workflows/onvif-release-e2e.yml) 的固定 SHA 和 production Chromium 结构，新增独立的天眼验收目标，不以既有 ONVIF workflow 的绿灯替代。

关键验收矩阵（每项必须标通过/失败/未验证及证据）：

1. **区域**：省→市→区县、直辖市、编码变更、权限裁剪；默认不全展开，缩放/图层切换保持筛选。59 秒不跳；≥60 秒只接新邻区事件；本区新上报重置；非邻区、旧事件、回放、锁定都不跳。
2. **任务**：双类型创建与同请求幂等，范围固定；关面板继续、重开恢复，手动停后不再产生观测，跨授权读写都失败。Worker 重启和撤销权限测试必须有旧执行者写入拒绝。
3. **观测/回看**：同机位重复命中合并；空档不动位置、不补图且区分采样未命中、机位离线、采集错误；A/B/C 各留末次图；回看不被实时事件覆盖，显示新增数；「回到最新」恢复。时间轴拖/键盘和 390/412px 下可用。
4. **路线**：A→B 与 C→A 分别按起终点规划；驾驶与步行请求隔离；路线超时、限额、无许可时不画直线。确认没有把目标标识和设备内网地址送给地图服务。
5. **证据**：浏览器真正渲染截图和录像首帧，时间窗正确；无录像和过期分别提示，空窗不回落直播；过期签名、越权、回收与设备断线行为都实际触发一次。
6. **可靠性**：SSE 断开重连、重复、乱序、晚到、游标超窗、权限修改；无丢失、无越权、无未界定重复。前后端双仓使用相同 schema 版本和固定 SHA；断网与恢复不重复启动任务。
7. **报告**：列出 commit SHA、配置开关、运行环境、DB/存储/媒体版本、测试命令、原始日志/截图、性能分位和未验证边界。报告中不得出现密钥、真实媒体或证据签名。代码与 CI、端到端报告通过后再按 dev→主干评审；本 RFC 不合并其他候选、不发布包。

## 9. 待评审决策

1. 正式区域拓扑数据的来源和更新责任；变更时历史区域快照政策。
2. 哪些非身份事件源最先接入、是否统一使用固定的授权演练机位、保留期与容量对象的责任模块。
3. 证据签发与现有预览授权可复用的边界；端点前缀和 paired CI 由两仓共同维护。
4. 是否接受「合成演练优先、真实对象另评审」为不可跳过的边界，以及性能/回归测试门槛。
