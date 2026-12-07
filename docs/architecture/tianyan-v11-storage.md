# 天眼 V11：存储、时序事件与地图读模型

状态：供 [产品化 RFC](tianyan-v11-productization.md) 评审。本页是拟议方案，不是已上线存储配置或压测结果。部署顺序仍是合成演练 → 授权非身份事件，未扩大真实人员或车牌业务范围。

## 1. 结论：先用三层，别把 Redis 变成主库

**SQLite、MySQL/InnoDB 或 PostgreSQL 做事实和可恢复的增量；Redis 做快速通知、可重建的缓存；对象存储放截图和短片。** 地图底图仍由地图服务提供。已有任务调度、回放授权和 Redis Pub/Sub 都继续复用，不因为这个页面再引入一套调度、消息中间件或时序数据库。首期按如下兼容契约实施，不把数据库切换变成必选迁移。

### 三库兼容：核心功能一致，容量按部署档位验收

默认复用 Voglander 当前配置的业务库，不为天眼另装 PostgreSQL。**PostgreSQL 与 MySQL/InnoDB 是生产选项，SQLite 是受支持的单机、轻量和演练选项**。以下 PostgreSQL SQL/DDL 是参考实现，不是启动依赖。三库都必须支持事件去重、带权限的时间轴翻页、事件/Outbox 原子提交、已发布 Feed 断线补发、任务停止防旧写、版本化行政区和机位归属。截图短片仍走对象存储；Redis 仍只通知和缓存。

| 能力 | PostgreSQL / MySQL InnoDB | SQLite |
| --- | --- | --- |
| 已发布 Feed | 事务中用范围主键 `SELECT … FOR UPDATE` 锁住 `ty_feed_head`，分配序号、写 Feed、标记 Outbox 后一并提交；不把序列或自增 ID 当已提交游标 | 单实例、同机本地磁盘、WAL；写路径用短 `BEGIN IMMEDIATE` 事务或等价驱动配置，串行分批物化；对 `SQLITE_BUSY` 有界重试与背压。即便启用 WAL，也只有一个并发写者。不支持多个应用节点共享该文件 |
| 时间与分页 | 三库基线统一存 UTC epoch 毫秒（BIGINT / SQLite INTEGER），API 输出 ISO 8601；按 `occurred_at_ms < :t OR (occurred_at_ms = :t AND observation_id < :id)` 做复合游标翻页，避免依赖带时区 SQL 类型或元组谓词计划 | 同左；不按本地时区或日期字符串排序；ID 使用相同规范和显式比较规则 |
| 地图 | 通用的行政区编码、邻接表、机位经纬度以及有界 BBOX 候选查询。PostGIS / MySQL 空间索引属于单独验证的可选增强 | 同样支持静态区划、邻接、点位归属及视口过滤；精确多边形谓词不属于首期三库必选能力 |
| 生命周期 | 普通表+复合索引起步，按引擎验收后再启用分区、原生 JSON 或空间索引；不能削弱唯一性 | 有界保留、批量清理、小并发；声明磁盘与写入上限，不承诺和服务型数据库同吞吐 |

共用一套领域服务、REST/SSE 和测试夹具；方言只落在迁移、原子幂等写入、锁/事务、查询计划和可选加速。三库都先保留去重唯一约束，重复同 payload 返回规范 ID，冲突 payload 显式报错；不用会吞掉非唯一性错误的忽略式 SQL。快照和高水位要来自同一读快照（PostgreSQL 显式 REPEATABLE READ，MySQL 一致性读事务，SQLite 同一读事务），不能把两次独立查询拼为同一点。按仓库实际支持的版本固定 CI 镜像、SQLite 驱动和运行库版本，实际跑空库迁移、已有库升级、时间并列翻页、乱序提交、重启补发、锁忙/死锁重试和越权读；容量、HA/备份恢复按部署档位另测，跨数据库迁移也不是更换连接串即完成。

[SQLite 事务与单写者](https://www.sqlite.org/lang_transaction.html) · [SQLite WAL 与同机限制](https://www.sqlite.org/wal.html) · [MySQL InnoDB 的记录锁](https://dev.mysql.com/doc/refman/8.4/en/innodb-locks-set.html)

| 数据 | 权威存储 | 首期读法与可选加速 | Redis 丢了会怎样 |
| --- | --- | --- | --- |
| 离散事件、跟踪观测、任务状态和审计 | 业务 SQL 库 | 事件时间范围＋游标；单任务回看；热榜确有压力再加 ID 索引 | 可直接查询，证据引用、停止状态不丢 |
| 增量游标与待发送变更 | 业务 SQL 库：事务 Outbox + 短保留 Feed | Redis Pub/Sub 只通知“有更新”，浏览器恢复用 SQL Feed 游标 | 跨节点通知可能晚一点，后台补扫追回，不丢已提交事实 |
| 行政区、父子层级、邻接、机位位置及归属版本 | 业务 SQL 库 | 按版本查字典和邻接；Redis 缓存子级、邻区与公开或受控点位候选 | 暂时回源，不能自动把未授权区域补进来 |
| 机位在线状态、视口候选、短窗统计 | 设备权威状态或业务 SQL 读模型 | 热状态有 TTL；按授权边界缓存候选 ID，按需加 GEO 或 ZSET | 显示“状态未知/热缓存空”，回源；不把未知当离线或无事件 |
| 地图底图、瓦片、卫星图 | 地图厂商 | 走厂商 SDK/CDN；不把瓦片当 Redis 业务缓存 | Redis 故障不影响从厂商加载底图 |
| 机位间参考路线 | 地图服务生成；非事件事实 | 获许可才短缓存；键区分模式、有向起终点和算法版本 | 重新算，失败显示无路线，不补直线 |
| 证据截图、短片与录像引用 | 私有 MinIO/S3 或既有本地对象实现；SQL 库存元数据；原录像仍走既有录像服务 | 校验授权以后签发短期链接，录像按源有界读取 | 仍可鉴权与签发；签名链接不做共享缓存 |
| CPU、设备心跳计数、采样/推理延迟 | 既有指标系统，如 Prometheus | 按指标采样和聚合 | 与事件证据归档相互独立 |

为什么不把时序事件放 Redis：这里的“时序”主要是带设备、区域、权限、证据、版本的**离散记录**，还要用准确时间窗反查证据、去重、补发和审计。Redis Streams 能读写有序日志、消费组和截断，但复制/故障切换存在持久性边界；不适合作为此处唯一事实或长期分页索引。[Redis Streams 与消息安全](https://redis.io/docs/latest/develop/data-types/streams/)；[Redis 复制说明](https://redis.io/docs/latest/operate/oss_and_stack/management/replication/)。

不在首期引入 RedisTimeSeries、TimescaleDB、Kafka 或 ClickHouse：指标不用事件库，现阶段事件查询是有限时间窗的运营检索。如果压测显示长期聚合成为主负载，再加从权威 SQL 库导出的分析副本；如果跨节点分发落后，再评估 Redis Streams/专用消息设施。两者都不是另一个可写的事实库。

```mermaid
flowchart LR
  Producer["授权事件源"] --> API["归一、去重、写入"]
  API --> PG["SQL 业务库：事件、任务、观测、地理目录"]
  API --> O["同事务 Outbox"]
  O --> F["持久 Feed：按授权域分配游标"]
  F -- "提交后仅通知" --> R["Redis Pub/Sub／热缓存"]
  R -- "唤醒" --> SSE["鉴权 SSE"]
  F -- "恢复与补发" --> SSE
  PG -- "历史、地图范围与权限复核" --> UI["前台地图与时间轴"]
  SSE --> UI
  OS["MinIO／S3／既有录像"] -- "授权签发后直读" --> UI
```

## 2. 关系型表与键（PostgreSQL 查询/运维示例见注）

以下以 `scope_id` 表示经授权系统定义的隔离域，和地图 `adcode` 不同。对外用不透明事件/任务 ID；内部使用复合范围键。时间按 UTC epoch 毫秒；下文 `occurred_at` / `received_at` 分别指物理列 `occurred_at_ms` / `received_at_ms`，显示层统一转换为用户时区。现有等价元数据（例如证据对象、设备通道、业务调度）优先复用，表名是逻辑边界而非要求复制一份已有数据。

| 表 / 读模型 | 主字段和约束 | 关键索引 |
| --- | --- | --- |
| `ty_event` | `(scope_id,event_id)`，类型、等级、机位、区域及字典版本、`occurred_at`、`received_at`、`revision`、时钟质量；可选字段才进小体积 JSON；通用基线存文本、入库前校验 | `(scope_id,region_code,occurred_at DESC,event_id DESC)`；`(scope_id,camera_id,occurred_at DESC,event_id DESC)`；跨区域总览确有压力才补范围内时间索引 |
| `ty_event_ingest_key` | 唯一 `(scope_id,producer_id,producer_event_id)` → canonical event ID、初次时间、输入摘要。不同来源的更正需用版本化更新，不能覆盖幂等键语义 | 唯一键解决跨窗口重复投递；清理不得短于可接受的重试/补报窗口；超期输入显式隔离或拒绝 |
| `ty_track_task` | `(scope_id,task_id)`，目标引用、授权主体、不可变区域版本、状态、revision、fence/既有租约引用 | `(scope_id,owner_id,updated_at DESC,task_id DESC)`；请求幂等键同主体隔离；使用既有业务调度的状态索引 |
| `ty_observation` | `(scope_id,task_id,observation_id)`，机位可空、观察与入库时间、HIT / NO_MATCH / SOURCE_GAP / PENDING_VERIFICATION、fence、证据引用；同一采样输入的观察幂等 | `(scope_id,task_id,occurred_at DESC,observation_id DESC)`；`(scope_id,task_id,camera_id,occurred_at DESC,observation_id DESC)` |
| `ty_last_observation`（按需） | `(scope_id,task_id,camera_id)`，按 `(occurred_at,observation_id)` 比较更新；晚到旧事件不能覆盖末次；这是可重建读模型 | 只更新命中，不把无数据转成新位置；小选区先用索引现查 |
| `ty_evidence` | `(scope_id,evidence_id)` 对应观察、机位、UTC 窗、类型、状态、对象键或原录像引用、摘要、到期时间 | 范围为复合外键前缀；`(scope_id,observation_id)`；分批回收到期索引 |
| `ty_outbox / ty_feed` | Outbox 待分发变更与业务写事务绑定；Feed `(scope_id,seq)` 是**已发布**游标，带实体 ID、revision、类型、发布时间、失效状态 | Outbox 状态/下次重试，Feed 主键主读，按发布时间分批回收；唯一来源 Outbox ID 避免重复物化 |

`occurred_at` 用于历史时间轴，`received_at` 用于延迟和晚到判断，Feed `seq` 用于增量传输；三者不能混用。例如机位晚补一条 10 分钟前的事件，要插回历史，不回拨地图，也不满足“邻区新上报”自动跳转。

```sql
-- 单任务历史页；提交授权与租户范围后执行；首屏省略游标条件。
SELECT observation_id, occurred_at_ms, camera_id, kind, evidence_id, revision
FROM ty_observation
WHERE scope_id = :scope_id AND task_id = :task_id
  AND occurred_at_ms >= :from_ms AND occurred_at_ms < :to_ms
  AND (occurred_at_ms < :before_ms
       OR (occurred_at_ms = :before_ms AND observation_id < :before_id))
ORDER BY occurred_at_ms DESC, observation_id DESC
LIMIT :page_size;
```

以下分区/计划写法以 PostgreSQL 为例，不要求其他引擎照搬。索引按查询画像加，不默认给整段 JSON 加 GIN。先用普通表验证数据量和保留清理，按 `EXPLAIN (ANALYZE, BUFFERS)` 与实际保留窗口决定按 UTC 日/周/月范围分区，不能只定行数阈值。分区后主键/唯一键必须包含分区键；跨月的来源去重仍在不按时间分割的去重表做。需要通过事件 ID 找分区时，由 ID 目录返回规范时间键，避免全分区扫描。部署迁移需验证迟到数据、未创建分区和归档；不能让未来分区缺失导致静默丢写。[PostgreSQL 分区与唯一约束](https://www.postgresql.org/docs/16/ddl-partitioning.html)。

## 3. 实时路径：先确认落库，再通知浏览器

1. **入库事务**：先验来源身份和范围，校验去重键；写事件/观测/任务状态与 Outbox 同事务。事务没有提交就不能回应“已记录”。媒体对象异步上传，用状态区分“待归档”“可读”“过期”，对象完成后再写新 revision 和 Outbox。
2. **已发布游标**：Outbox 消费者可并发抢未处理记录，但首期在同一授权域锁住 `ty_feed_head` 短行锁，按批量号段生成 seq、写可读 Feed、标记 Outbox 已发布，三件事同事务。事务内不做网络请求，提交后再通知。不能直接用 PostgreSQL 序列值当“已提交最大值”：先拿号的事务可能后提交，会被游标跳过。监控单域锁竞争，高吞吐确需分片时游标扩展为各分片水位，不隐式当作全局顺序。
3. **快速唤醒**：Feed 提交后才用已有 Redis Pub/Sub 广播范围与高水位，不带身份证据或媒体。SSE 服务按域单次查询增量，鉴权后扇出；有活跃订阅但没收到通知时按受控周期扫高水位；没有活跃订阅不轮询。先保留例如 24 小时增量作为演练参数，超过窗口用新快照重开，不承诺用 Redis 回放历史。
4. **读写一致**：快照及 Feed 截止点同一个数据库一致性快照读取；快照可能已显示尚未物化到 Feed 的领域版本，后续补发由实体 ID+revision 去重。补发及实时送达都再次鉴权。游标绑定隔离域、授权版本与筛选版本，范围变化用明确 reset，不能混用旧游标。Feed 容易重建、Redis 故障可降级，不意味着可以随意删除 SQL Outbox 或重编号。
5. **故障隔离**：Redis 丢通知/清空，历史照查，实时用受控 SQL Feed 补扫，热点入口限流/短退避。业务 SQL 库不可写，拒绝确认新事件、任务与审计写入；若有已获批的持久边缘缓冲，按来源能力单独定义上限并重试，不用临时 Redis 写入冒充已提交。对象存储不可用只影响媒体，事件可保留原因和归档重试状态。

## 4. 地图结构：先做行政范围，确需几何时再加 PostGIS

| 结构 | 职责与索引 |
| --- | --- |
| `ty_region(code, version, parent_code, level, name, centroid, bbox, active)` | `(version,parent_code,level,code)` 快速下钻；省级/市级/区县可分层授权。名称搜索按同级/父级过滤，先不引入全文搜索集群。 |
| `ty_region_closure(version, ancestor_code, descendant_code, depth)` | 跨层查整个省、市的后代；封闭于同一字典版本。向下与反查索引分开，控制范围表大小；不靠截取编码前缀处理直辖市。 |
| `ty_region_neighbor(version, from_code, to_code, source, rule, verified_at)` | 从已许可拓扑生成或人工核对。跳转要精确同级、相邻、同权限；不能把 Redis 的“距离最近”变成邻接。发布后整体切换版本，保留旧版本引用和回滚记录。 |
| `ty_camera_map(scope_id,camera_id,binding_revision,device_channel_ref,region_code,region_version,lon,lat,datum,effective_from,effective_to)` | 机位位置、区域归属有来源和修订；`(scope_id,region_code,camera_id)` 用于范围视图。旧事件保留写入当时机位/区域快照。坐标未知不猜。 |
| `ty_region_boundary(version,code,geometry,license_ref)`（候选） | 仅有精确多边形/点落区/距离查询需求且有可用边界授权时部署 PostGIS；用 GiST+空间谓词做精确判断，业务邻接规则独立验证（只共角点不一定算邻区）。 |

**首期读法**：按授权范围与 `adcode` 查业务 SQL 库，结合 BBOX 与限窗返回聚合/点位。省/市的计数由同一批过滤条件产生；视窗拖拽请求用节流、按层级聚合，压测证明查询不达标才加分级读模型。需要对行政边界做点落区、相交或精确距离再引入 PostGIS；版本和 CRS 边界转换需单测。[PostGIS 索引与空间谓词](https://postgis.net/documentation/faq/spatial-indexes/)。

**Redis GEO 能用，但只做点位候选**：`GEOSEARCH` 的半径/矩形查找适合热点视口或附近有多少候选机位，不是行政多边形、邻接或权限判定。原生 GEO/ZSET 按 key 过期而非 per-member TTL；新增实时点位前就定义 `last_seen` 和 `ZREM` 清理/重建。先对授权域分桶、再回 SQL 库校验和补足；受限候选被截断时不能输出“精确总数”。未知坐标类型不进 GEO；只允许清楚记录 CRS 并在适配边界转换一次的点。[Redis GEOSEARCH](https://redis.io/docs/latest/commands/geosearch/)；[Redis GEOADD](https://redis.io/docs/latest/commands/geoadd/)。

**路线和底图不混存**：瓦片跟地图 SDK/CDN，行政数据走已有许可来源，不把高德离线查询表当产品缓存。[高德数据下载说明](https://lbs.amap.com/api/webservice/download)。路线许可允许才缓存短期引用几何，并由后端控制模式、坐标白名单、超时及额度；不能把案例标识、车牌或人员名传给高德，也不能把签过的媒体地址缓存给所有人。

## 5. Redis 键与运行参数

TTL 是演练建议值，不是证据保留规则。未达瓶颈只启用通知和区域字典缓存，不先实现所有键。

| 键示例 | 结构与内容 | 生命周期 |
| --- | --- | --- |
| `ty:region:v{version}:children:{code}` | String 小 JSON；版本化的公开行政区字典，可选邻接索引走独立键 | 6–24h 加抖动；发布以新版本键切换，旧版本自然淘汰 |
| `ty:{scope}:status:{cameraId}` | Hash/JSON：状态、来源、`seen_at`、revision，仅授权后读取 | 约 30–120s；过期显示未知，回源与告警分开 |
| `ty:{scope}:geo:{shard}`（可选） | GEO 点位候选，配合有界最近活跃索引 | 机位更新/撤权/过期时删除成员，按授权域和地理桶限容量；换代重建 |
| `ty:{scope}:recent:{adcode}:{window}`（可选） | 有界 ZSET：分数为毫秒、成员为不透明事件 ID；只给首屏候选 | 约 5–15min + 数量上限；分数相同要有稳定 ID 次序，正式翻页走 SQL。过期重建不覆盖新 revision |
| `ty:{scope}:map-summary:{permRev}:{queryHash}`（可选） | 脱敏聚合／候选，不含画面；视口/筛选量化，只缓存有限组合 | 5–15s；权限和数据版本变动后不可复用。未经授权不能读计数 |
| `ty:{scope}:route:{mode}:{originKey}:{destKey}:{providerVersion}`（许可允许才上） | 有向、模式区分的参考线；无用户/设备真实标识 | 数分钟起步、硬上限、限流与同键合并；失败态短暂退避，不直连 |
| `ty:feed:hint:{scope}` | Pub/Sub channel，只带高水位；不是 Redis key/持久日志 | 无 TTL 概念；通知不保证送达，SQL Feed 随时可核对 |

缓存优先用 cache-aside、读穿合并、TTL 抖动、失效重建，禁止用 `KEYS *` 批清生产。已有 Redis 还可能承载认证会话、业务锁/租约；地图缓存不能通过更改共享实例淘汰策略挤掉关键状态。先独立预算、命名与指标；需要淘汰就隔离缓存实例/资源池。监控命中率、回源、淘汰、对象内存、热点键与无 Redis 行为；恢复试验在隔离环境做，不能清生产 Redis 验证。

## 6. 容量、保留和迁移门槛

- **按事件算，不按视频帧算**：若持续 10 条新记录/秒，30 天约 2,592 万条；以每条行＋索引 0.6–1.2 kB 作粗估，约 16–31 GB。100 条/秒约 2.59 亿条、156–311 GB。这里未计 WAL、复制、膨胀、证据、Outbox/审计及备份；正式用代表性数据测 `pg_total_relation_size` 和写入、清理成本。30 天是测算输入，不是隐私保留承诺。
- **Redis 按热窗上限算**：15 分钟内 10/100 条每秒约 9,000/90,000 个事件 ID，再按缓存重复倍数、key/member 实测开销、复制及头寸算。不能把“每条业务 JSON 1 kB”直接等同于 Redis 内存。媒体量另算：每张大小 × 每日保留张数，短片按实际码率×时长，给各类业务不同保留期和配额。
- **先加最小索引，再加组件**：基线跑“本区最近 15 分钟事件／时间轴后翻页／授权聚合／地图换范围”冷暖两组；若索引与分页已经满足 RFC 门槛，不加 ZSET/GEO。历史窗口变长、清理/扫描超出预算才按测量调分区；只有精确边界空间查询才启用 PostGIS；只有隔离压测出分发瓶颈才引入有界 Streams，并保留 SQL Feed 恢复路径。
- **保留与恢复分开**：事件元数据、增量回放、证据和访问审计分别定期限。PostgreSQL 生产有 WAL/PITR 与复原演练，复制或恢复指标写明异步/同步口径；不声称 Redis 开 AOF 就是零丢失。演练报告分别验持续写入、重建缓存和数据库灾备，不用老的 20,000 设备信令成绩替代。

### 首期硬验收

1. 一批事件确认落库后切断 Redis 通知或重启独立测试 Redis，快照/历史回看照常，连接补发可达同一高水位；重复投递无重复事件、无 UI 重复计数。
2. 两事务逆序提交、Outbox 取出后崩溃、Feed 提交前/后崩溃、通知发送失败各测一次；验证游标不漏，重启续跑；跨域、权限撤销、超窗游标的返回明确。
3. 提交跨月重复事件、更正、晚到旧位置与停任务后僵尸写入；验证去重有效、尾部不回退、数据库分区演练不漏行。
4. 试同城不同权限、相近但非相邻区域、直辖市、未知 CRS、范围边界和撤权；候选/聚合不泄露。路线在步行/驾车和返程缓存中互不复用；超时不画线。
5. 并发压测用一套稳定数据与固定前后端 SHA，记录有/无 Redis 的延迟、数据库负载、Redis 内存/命中率、证据对象大小与恢复时间。没有报告前，不得写“已满足生产容量”。
