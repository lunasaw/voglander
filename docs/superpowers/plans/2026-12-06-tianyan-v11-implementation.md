# 天眼 V11 实施方案

> 按任务编号实施，每个任务先补失败用例，再写最小变更，运行目标测试，最后提交。本文是待评审的工程方案，不是已交付功能或验收报告。

**目标：** 在 Voglander 正式前台用确定性合成机位完成「事件上报 → 地图找事件 → 启停演练任务 → 时间轴 → 对应原画面」；保留 V11 的地图优先、区域分层、证据气泡、邻区锁定和两种参考路线。

**架构：** 沿用 Spring Boot/Vben 双仓；业务 SQL 存事件、任务、地图目录、证据元数据和恢复游标，Redis 只做可丢失的唤醒/缓存，证据字节走私有对象存储或现有录像接口。高德只负责底图及合成机位间参考路线。首期不加新微服务、消息集群、时序库或 PostGIS。

**依据：** [技术 RFC](../../architecture/tianyan-v11-productization.md) · [存储设计](../../architecture/tianyan-v11-storage.md) · [实现就绪评审](../../architecture/tianyan-v11-implementation-review.md)。后端/前端起点沿用 RFC 的固定源码 SHA；实施分支建立时重新核对 dev，更新基线，不把旧验收算到新提交。对前期资料中含混的“提交序号”和“固定整个历史分页快照”，以本文的发布游标/历史分页规则待联合评审确认。

## 1. 首期产品边界与默认值

- **进入**：保留菜单入口，未启用显示原因；独立前台路由。地图全屏，无额外顶栏；左侧区域/搜索/图层，右上当前任务/证据，底部可收起时间轴。标准/卫星/深色切换只改地图层，不重建任务、连接或播放器状态。
- **找事件**：行政区树默认收起，按层展开，支持代码/名称搜索。省级看城市统计，到城市才看事件，区县是额外筛选；直辖市跳过纯占位层。搜索可直接输入并定位，不要求先选省。地图首屏有图时显示最多 5 张，窄屏最多 3 张；优先不同机位的最新可用截图，数量不足按实展示。每卡有短标题、机位、当地时间和截图；悬停/聚焦、停留回看或手动暂停时不轮换，不抢当前选中项。
- **看邻区**：仅已选城市、已授权邻接、当前连接已追平、非锁定/回看/拖拽/弹层，且本区 60 秒内没有有效新上报，才响应邻区实时新事件。初始历史、补发和晚到不触发；相邻候选同批按收到时间和事件 ID 决胜，一次只跳一处。进入新城重置 60 秒冷却；解锁不消费历史候选。支持减少动态效果和取消过渡。区划和浏览范围不是权限，也不能改变任务固定设备集合。
- **演练任务**：车辆使用名单内的模拟标识、人员使用 P-01/P-02 等合成样本 ID；创建时冻结当前选中区域/目录版本和允许的机位集合。父任务不显示硬倒计时，可手动停；子运行窗有限、受配额和授权约束。允许多个任务存在，但工作台同一时间只突出一个；刷新从服务端找回授权的进行中任务，优先恢复会话内最后选中且仍可读的任务，不可读则清空，不存目标到 URL。
- **时间轴与证据**：类型区分命中、已采样无匹配、未执行/断流、错误与待确认。空档不移动地图；各机位保留最后一张未过期且仍有权的可用截图，不被另一机位覆盖；“最后一次命中”和“最后一张可用截图”分别展示。历史视图只增加未读计数，不改选中项；“回到最新”才重新跟随。红色有向线标“参考路线”；人员步行、车辆驾车，返回 A 重新算，不画推定轨迹或兜底直线。
- **不交付**：真人跨机位身份识别、真实车牌归属查询、真实目标持续监看、生产真机互通和跨区容量。正式源只在另一个评审/发布阶段接入获授权的非身份事件，不扩展演练目标匹配。原型凭据和媒体不进仓，服务端安全码用部署秘密，地图厂商请求不携带目标标识。

## 2. 文件归属和交付链

| 责任 | 拟新增/接入位置 | 产出 |
| --- | --- | --- |
| 契约与 QA | 后端 docs/contracts/tianyan/v1/openapi.yaml、feed.schema.json、fixtures/；docs/benchmarks/tianyan-v11/ | 唯一 schema 源、固定夹具、脱敏报告 |
| 后端 API | voglander-web/src/main/java/io/github/lunasaw/voglander/web/api/tianyan/ 下的 TianyanQueryController、TianyanTaskController、TianyanFeedController、TianyanEvidenceController | 平台鉴权、校验、错误与传输；不在 Controller 持有状态 |
| 后端应用 | voglander-service/src/main/java/io/github/lunasaw/voglander/service/tianyan/ 下的 CatalogQueries、TaskCommands、ObservationWriter、FeedPublisher、EvidenceResolver、ReferenceRouteService；接入现有 vision 调度、地图代理和回放适配 | 策略、事务、复用媒体与观测 |
| 后端仓储 | voglander-repository/src/main/java/io/github/lunasaw/voglander/repository/tianyan/ 下的 CatalogStore、EventStore、TaskStore、FeedStore；迁移接现有各引擎入口和 SQLite 启动迁移器 | 三库相同关系语义和独立方言事务测试；不另引入迁移框架 |
| 前端 | apps/web-antd/src/views/tianyan/ 下的 index.vue、map/、ribbon/、evidence/、state/、api/；生成类型随前端 PR；复用已有地图 loader、路线取消和播放器 | 页面、状态机、鉴权 SSE 适配、组件与浏览器测试 |
| 持续验收 | 后端 .github/workflows/tianyan-paired-e2e.yml 和 scripts/tianyan/；前端 apps/web-antd/tests/tianyan/ | 固定两仓 SHA、三库测试、生产构建截图与原画播放，不用 ONVIF CI 代替 |

类名/位置是拟新增文件；实施时沿仓库模块内依赖方向放接口，不把后端模块全部耦合进去。先做契约 PR（C0），数据库/目录/任务 PR（B1-B3），前端壳与数据 PR（F1-F2）可用同夹具并行；E1 配对通过后才完善邻区和真实高德接入（M1），最后 R1 生成候选报告。所有阶段可在 feature flag 关闭时合入 dev，不表示主干发布通过。

## 3. API、事件和默认参数

统一 /api/tianyan/v1，沿用现有登录。scopeId 从授权上下文解析；regionCode 是过滤维度而非授权来源。每个资源端点和聚合统一用服务端授权视图；比较 scope、资源权限和 authzVersion，不接受前端自报范围。响应时间统一 UTC ISO 8601，空集合为 []，无覆盖/无机位为 null 而非 0 或假坐标。错误体使用平台包装，至少含 code、message、requestId、retryable；敏感详情不进提示、URL、日志或 SSE。

| 接口 | 请求要点 | 返回与行为 |
| --- | --- | --- |
| GET /capabilities | 无 | enabled、reason、schemaVersion、regionVersion、routeModes、evidenceKinds、limits、serverTime；仅允许能力可见 |
| GET /regions | parentCode、q、limit、cursor、version | items[{code,parentCode,level,label,hasChildren}]、下一页；顶层 parentCode 省略；邻接另由 GET /regions/{code}/neighbors 返回授权子集 |
| GET /events / GET /event-aggregates / GET /recent-evidence | 三者共享 regionCode、regionVersion、kind、from、to、q、bbox；分页只用于列表 | 聚合返回按下一级分桶和统计截止时间，不保证后续分页总数冻结；近期图用可用证据 ID，只取 3–5 张，不在结果放长期媒体 URL。geo/计数先授权再聚合 |
| POST /tasks | Idempotency-Key；targetType、targetRef、regionCode、regionVersion | 201 或重试重放原任务。相同主体和键、规范请求体不同 409；空授权机位拒绝；返回 taskId、scopeSummary、revision |
| GET /tasks；GET /tasks/{taskId} | 目录 state、cursor；详情仅 taskId | 目录按 updatedAt、ID 稳定翻页；详情含 state、collectionHealth、cleanupState、observedLatest、lastEvidenceByCamera、snapshotCursor |
| GET /tasks/{taskId}/observations | before、limit、from、to | 降序页、nextBefore；按发生时间 + ID。原始观测或稳定的区间投影须选一个：首期接口返回原始观测，UI 仅合并连续相同机位与类型；跨页拼接保留节点 ID |
| POST /tasks/{taskId}:stop | Idempotency-Key；无需浏览器提交当前 fence | 202 表示停止事务已提交、清理进行中；已停重试返回现有状态。任务已经终止则不重新启动 |
| GET /feed | workspace/任务订阅选择、after；Authorization header；不放 URL token | SSE event + id，按重连规则追回；reset 与 ready 为控制帧，不当成业务事件 |
| POST /evidence/{id}:open | kind=IMAGE 或 RECORDING | 审计且复核权限，返回 availableFrom/To、captureAt、openStatus、mediaUrl、expiresAt；先展示截图。无录像、不可定位、过期、暂不可用各有独立状态 |
| POST /tasks/{id}/reference-routes:resolve | fromObservationId、toObservationId | 服务端按任务决定方式，派生有向 routeKey；异步返回 PENDING 或 READY/UNAVAILABLE，READY 才带几何；保留请求版本用于取消旧画线 |

建议首轮参数（验收固定，不是生产 SLA）：默认近期 15 分钟、事件页 50 条且上限 200、单次可查 24 小时、搜索去抖 250 ms、视窗请求至少间隔 250 ms，正常租约/采样参数复用既有配置。Feed 保留试用 24 小时，活跃连接 1 秒受控补扫、15 秒心跳，发送缓冲有界；超限断开，以最后已消费游标续接，不丢弃中间事件后伪报成功。媒体签名建议 ≤60 秒；优先现有有权实时检查的同源入口，私有对象签名方式的残余有效期必须可度量。用独立配置限流及保留，所有数值经实际容量评审再定。

**状态/错误：** 状态 STARTING→RUNNING→STOPPING→STOPPED；FAILED、POLICY_REVOKED 是终态，资源清理另有 PENDING/RETRYING/DONE。资源无权按平台规则返回 404/403，不透露存在；旧区划 409 REGION_VERSION_CHANGED；重复键冲突 409 IDEMPOTENCY_MISMATCH；429 QUOTA_EXCEEDED 伴退避；503 TEMPORARILY_UNAVAILABLE。证据使用业务状态区分 ONLY_IMAGE、NO_RECORDING、UNSEEKABLE、PENDING、EXPIRED，不滥用 404 表示“有事件但没录像”。面板打开/折叠、回看/实时、在线/追平独立于任务状态。

## 4. 数据、事务与可恢复实时

| 关系 | 最小键／约束／查询 |
| --- | --- |
| ty_region、ty_region_closure、ty_region_neighbor | 版本+code 唯一；父子、祖先后代、邻接分别索引；字典与邻接先导入暂存版本、校验再原子切换；旧版本只读留到引用到期 |
| ty_camera_map | scope_id+camera_id+binding_revision；保存 protocol/device/channel 稳定引用、区域/字典版本、坐标及 CRS；活动映射唯一性由跨库可实现的单独当前指针保证。未归属机位列待处理，不猜坐标 |
| ty_event、ty_event_ingest_key | 事件主键 scope_id+event_id；来源去重 scope_id+producer_id+producer_event_id 唯一，带 payload 摘要；事件索引 scope_id+region_code+occurred_at_ms+event_id、scope_id+camera_id+occurred_at_ms+event_id。数据更正走 revision，不凭更正覆盖去重键 |
| ty_track_task、ty_task_origin_key、任务机位快照 | scope_id+task_id；同一主体、操作、请求键唯一；actor/owner、region/version、fence、revision 和 lease 引用；列目录索引 scope_id+owner_id+updated_at_ms+task_id；运行时取冻结集合与当前授权交集 |
| ty_observation、ty_last_observation | scope_id+task_id+observation_id；同任务采样输入唯一；索引 scope_id+task_id+occurred_at_ms+observation_id。末次只用已确认 HIT，按时间与 ID 比较更新；证据就绪单独更新最后可用截图指针 |
| ty_evidence | scope_id+evidence_id；机位和 UTC 证据窗、媒体状态、对象键/录像引用、摘要、retention；到期索引，异步转状态，授权前不回签 |
| ty_outbox、ty_feed_head、ty_feed | 事务 Outbox 带不可变实体 ID、修订、变更前后范围和 retry_at；scope_id+seq 为 Feed 主键，scope_id+outbox_id 唯一；head 保存已发布水位和最旧可用序号 |

- **数据库兼容**：使用 UTC epoch 毫秒 BIGINT/INTEGER，ID 用统一规范与二进制比较语义；分页按 time<t OR (time=t AND id<i)。MySQL/InnoDB 和 PostgreSQL 用唯一键锁头行，SQLite 单机本地文件、WAL、短写事务、有限重试与背压。最小版本从仓库支持矩阵锁定到 CI（镜像/驱动均记录）；缺一档则该数据库不得宣称可交付。不把原生 JSON、分区、空间扩展当必需。无需新购数据库或改变既有库；停用/回退不删原有录像表。
- **写入与停止**：1）归一并校验权限/来源。2）开始事务，命中唯一键就比较摘要并返回 canonical ID；不可吞其他 SQL 错误。3）任务观测写入先锁/条件校验任务和 fence；业务记录与 Outbox 同事务提交。停止使用同一守卫，状态与 fence 先同时推进再通知资源清理，旧 worker 结果拒绝并记计数；崩溃后由可重试清理器收尾。不因媒体上传失败回滚已确认且有效的事件。禁止在 DB 事务内调用地图、对象存储或媒体。
- **发布与重连**：发布器在同一个事务里锁定 scope 的 head、分配 seq、插 Feed 并标记 Outbox；提交后 Redis 仅提示水位，周期兜底从 SQL 读。不得用自增事件 ID 作已提交游标。快照和水位读同一个事务快照；快照可能已包含尚未发布的更新，因此前端只接受更高 revision。订阅按 seq 排空至连接建立时的截止水位，再发 ready；之前的数据禁止触发邻区移动，即使有新收件时间。控帧携带不透明 resumeCursor，允许跨过不可见行但不公开原始水位；绑定主体、scope、筛选摘要和权限版本。权限变化、过期或超窗发 reset，关闭旧流并重取；签过的媒体不继续复用。公开 ID 只给有权者。
- **更正/撤回**：对观察事件用 event.upsert、event.remove、observation.upsert、observation.remove、task.state、evidence.state；同一规范实体 ID 维护最后 revision（含墓碑）。范围更正从 A→B 时，原筛选且仍授权的会话收到仅 ID/revision 的移除，新筛选收到更新；字段不跨权限展示。权限变更直接 reset/清理，不用普通事件伪造撤权。若事件更新比对成本超限，明确通知前端刷新相关聚合，不在旧卡计数上做不可靠的 +1。
- **历史一致性**：历史游标独立于 Feed，签入查询摘要、范围和最后发生时间+ID；不承诺跨请求冻结已更正/晚到数据。合并后按 ID/revision 去重，按需刷新可见页和聚合，不重置用户的回看锚点。空档可合并但不可显示虚构位置，晚到可插回历史，不覆写较新的末次。
- **媒体一致性**：先落 PENDING 和预期对象引用，异步写入幂等对象键并核对摘要；成功再在 SQL 更新 READY 与 Outbox。补扫处理对象已成而元数据未成、对象缺失、过期清理失败；先拒绝新签发再删，记录清理结果。证据录像映射不到 UTC 段时保持截图或明确不可播放，不走实时 WebRTC 兜底。

车辆演练创建体：

```json
{
  "targetType": "VEHICLE_DEMO",
  "targetRef": "V-01",
  "regionCode": "440100",
  "regionVersion": "fixture-v1"
}
```

SSE 观测消息体（外层用 SSE event/id 传输）：

```json
{
  "type": "observation.upsert",
  "taskId": "t-01",
  "entityId": "ob-b-01",
  "revision": 3,
  "kind": "HIT",
  "cameraId": "B",
  "observedAt": "2026-12-06T12:00:20Z",
  "receivedAt": "2026-12-06T12:00:21Z",
  "evidenceId": "ev-b-01"
}
```

C0 将这些示例落为机器可校验的契约夹具，并补齐空值、错误体和控制帧样例。

## 5. 按工单推进

每个工单交独立小 PR；明确消费者和测试，不按一个大前端 PR 与大后端 PR 平行到最后才联调。

| ID／负责人／前置 | 实施动作与产出 | 验收检查 |
| --- | --- | --- |
| C0 双仓+QA／无 | 先写 OpenAPI、SSE schema、生成 TS 类型、状态转移表、固定时钟和合成 A/B/C 夹具；记录历史分页与聚合快照决策 | 构建 schema 正反例，版本兼容门槛；前端仅用同一契约 mock 走查，禁止各写一套字段名 |
| B1 后端仓储／C0 | 用既有迁移器建立 §4 schema，三库空库与历史库迁移；导入版本化演练目录、机位映射、授权裁剪和查询 | 三库各保存/读取并列时间、大小写和 ID 排序一致；重复迁移、不支持版本醒目失败；跨授权统计为零泄露 |
| B2 后端应用／B1 | 创建、目录、状态恢复、停止；接有限子窗、跨窗口续作、幂等与 fence；合成事件写入与证据 PENDING | 并发同键只生成一个任务；停止后旧 worker 无新命中；授权撤销触发停并重试清理；续窗不会启动两个有效 worker |
| B3 后端实时/媒体／B2 | 发布器、SQL 补扫、鉴权 stream、快照水位；对象对账、授权签发和 UTC 回放适配 | 逆序提交、崩溃前后恢复、Redis 消失仍能补齐；权限 reset；回放命中两个不同色块/编号和 UTC 段，空窗不走直播 |
| F1 前端／C0 | 独立 Vben 页面、地图图层、分层区域和直接搜索、截图卡；从 mock 改接 B1；请求取消/过期版本忽略 | 省→市→事件，直辖市、窄屏、0/1/5/海量，地图故障不阻断列表与任务，手动操作不会被旧回包打断 |
| F2 前端／C0，最终接 B2/B3 | 任务运行面板和目录恢复、时间轴、证据播放器、实时/回看状态及未读数、键盘焦点、卸载清理 | 刷新/重连不重建任务；失配空档不跳；回看未读新增不抢画面；并列/乱序/删除收敛；桌面和 390/412 px 不遮控件 |
| E1 QA+双仓／B3 F1 F2 | 用最小城市和 A/B/C 走完整链路，不依赖高德在线；三库核心用例和固定前端构建入 CI | 按 §6 输出同一报告，各 DB 单列结果；后端绿灯不能替代浏览器真播放 |
| M1 前端地图+后端代理／E1 | 补城市邻接状态表与锁定，部署键分离；开合成坐标的步/驾路线允许清单和配额，方向缓存按获准模式和坐标版本，处理超时、额度、改范围旧回包 | 59/60 秒、同时多邻区、解锁无补跳、补发不跳；A→B→C→A 真高德独立烟测，人员与车辆方式不同，拒绝路线时不造线 |
| R1 QA/发布／M1 | 冻结两仓 SHA、DB/浏览器/依赖和图层配置；完成数据回滚、停用、限流、资源回收和容量复测 | 附截图/视频、命令、日志、数值与未覆盖项；同意门槛全过才提交 dev→各自主干的 release PR，保留旧工单/PR；不发包 |

估算只用于排优先级：C0 1–2 人日，B1–B3 7–12 人日，F1–F2 5–8 人日，E1/M1/R1 5–8 人日；可并行，不按总人日直接折算交付日期。最可能拖期的是旧录像 UTC 定位、MySQL/SQLite 相同语义、SSE 重连与 ACL，以及地图联调环境。C0 后以真实基线和采样报告重估，不先承诺排期。

## 6. 验收、上线和回滚

**夹具：** A/B/C 三机位、一个非邻区和一个同城无权机位；两组主体授权不同；合成事件时间 12:00:00/20/40/60Z，末次为 C→A；至少一条晚到、一条移出选区的更正、一次断流、一次真实空录像。录像用不同色块和嵌入秒标的短片，验收脚本从浏览器解码帧和时间窗确认内容，不只读 player ready。并行场景两位操作者、两任务；不使用真实人车标识。

| 门槛 | 执行方式 | 必须提供 |
| --- | --- | --- |
| G1 契约 | OpenAPI schema/正反例、生成 TS 及类型检验；新旧客户端兼容 | 规范版、冻结 SHA、CI 输出 |
| G2 三库 | 仓库 Java 17 测试入口跑 SQLite、MySQL/InnoDB、PostgreSQL；测试空库/升级、并列翻页、重复投递、停止竞态、死锁重试、Redis 故障和权限撤销 | 每引擎版本、迁移、测试数、时间、错误；不得用 H2 代替任一库 |
| G3 产品双仓 | 取固定后端 SHA、前端 production build SHA，Chromium 真操作；夹具代理覆盖降级，高德联网单独验证底图/路线 | 图片首屏、时间轴、3 种底图不丢状态、原画正确段、停止后资源归零的截图/结构化日志 |
| G4 稳定与容量 | 合成 50 机位/2 任务/10 浏览器 30 分钟为试验基线；p95 落库→可见 ≤2s、区列表 ≤500ms 是建议门槛；断 Redis 分开报告实时延迟；SQLite 单机按测量给独立上限 | 分位、背压、SSE 重连、数据库行锁/忙重试、Outbox 积压、媒体首帧及释放，注明环境和未验证项 |
| G5 发布 | 跑迁移/降级、默认关闭、紧急停采集与清理、授权撤销；确认无秘密或真实媒体流入日志和附件 | 测试报告注明通过/失败/未验证、可复跑步骤，产品/后端/前端/QA 逐项签字；CI 不替代端到端验收 |

**上线**：先加兼容表和索引、开隔离演练；准备读副本/备份策略（SQLite 走同机一致性备份，不复制裸正在写文件）、启用范围/角色白名单；演练通过后才讨论非身份事件源。缺地图凭据仍能查事件、看截图、停任务。发布分开开入口、采集和地图增强三个开关。默认监控 Feed 落后、授权拒绝、采集失败、对象孤立、播放器资源与 DB 繁忙；日志以关联 ID 串联，不记录签名及敏感输入。

**回滚**：先禁新任务与自动跟随/外部地图调用，安全停并回收现有任务，保留只读历史与证据；回到兼容版本后不删表。Feed 重建不得复用旧游标：发 reset 并快照恢复。对象清理在引用和保留窗口核对前不执行；配置回滚不能把素材或日志放到公共桶。若某一数据库门槛失败，整体功能不宣称三库通过，先修对应方言再提交验收报告。

**开工前拍板的四项**：首期获准的演练数据/区划供给责任人；三库实际版本基线；证据回放允许误差和录像来源；三库容量/保留档位。其他事项按上面的建议默认值开工，变更必须更新契约版本与对应测试。
