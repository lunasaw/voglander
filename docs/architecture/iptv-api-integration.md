# IPTV 元数据目录

本功能实现 [IPTV 查询](../../openspec/changes/iptv-api-integration/specs/iptv-data-query/spec.md)、[客户端](../../openspec/changes/iptv-api-integration/specs/iptv-api-client/spec.md)和[数据同步](../../openspec/changes/iptv-api-integration/specs/iptv-data-sync/spec.md)。默认关闭。只同步节目源目录的元数据，不获取直播地址、媒体、台标图片或节目内容。启用前完成 [1.0.39 三库升级和显式授权](../../sql/migration/1.0.39-IPTV-CATALOG.md)。

## 运行开关

| 配置项 | 缺省值 | 实际作用 |
| --- | --- | --- |
| `iptv.api.enable` | `false` | 为 `true` 时注册查询、日志和手动受理接口，以及元数据客户端 |
| `iptv.api.base-url` | `https://iptv-org.github.io/api` | 由部署管理者指定可信 HTTP(S) 目录。禁止认证信息、查询串、片段和重定向 |
| `iptv.api.timeout` | `30000` | 毫秒，允许 1 至 60000。用于连接和读取超时，读取数据时也检查累计耗时 |
| `iptv.api.retry-times` | `3` | 首次请求后仅 HTTP 5xx 可再试 0 至 3 次 |
| `iptv.api.retry-delay-ms` | `5000` | 每次重试前可中断的等待，允许 1 至 30000 毫秒 |
| `iptv.api.sync-cron` | `0 0 2 * * ?` | Spring 六段表达式，默认北京时间每天 02 时 |
| `iptv.api.sync-mode` | `incremental` | 定时模式为 `full` 或 `incremental` |

同步还需要业务任务引擎 `voglander.task.enabled=true`（缺省开启）及 `voglander.task.runtime-enabled=true`（缺省关闭）。IPTV 开关开启而工作线程未注册时，可查询本地目录，手动同步返回“同步任务未启用”，不会写入任务或同步记录。任务总开关关闭时不注册 IPTV 定时投递和恢复任务。各执行节点应统一开关、时区、数据源及 Redis 命名空间，避免没有同一处理器的旧节点认领任务。

## 接口与权限

仅接受有效的 `Authorization` Bearer 凭据。每次按当前有效角色核对精确权限码，停用及撤权即时生效。查询需 `iptv:view`。同步和日志只对持有 `iptv:sync` 的有效站点管理员（用户主键 1）开放。下列业务接口均以 `/iptv` 开头。

| 方法和路径 | 参数与返回 |
| --- | --- |
| `GET /channel/page` | `page`、`size` 和可选的 `name`、`category`、`country`、`language`。按创建时间和本地主键降序返回频道 |
| `GET /channel/get` | 必填正整数 `id` 为本地主键。不存在时返回“频道不存在” |
| `GET /category/list` | 分类按名称、分类键排序 |
| `GET /language/list`、`GET /country/list` | 语言和国家各按原始代码排序 |
| `GET /statistics`、`GET /channel/statistics` | 同一处理方法，返回频道、分类、语言和国家总量 |
| `GET /statistics/category`、`GET /statistics/country` | 分别返回各分类和各国家的频道数，含未使用的字典项。多分类频道在各自分类内只计一次 |
| `POST /sync/trigger` | 仅接受单个查询参数 `mode=full` 或 `mode=incremental`，无请求体。受理后返回 `syncLogId`，执行结果见同步日志 |
| `GET /sync/log/page` | `page`、`size` 和可选的 `status`（`RUNNING`、`SUCCESS` 或 `FAILED`）。按起始时间和日志主键降序 |

分页缺省第 1 页，每页 20 条，上限 1000，数据含 `total` 和 `items`。频道的 `channelId` 是上游原始字符串，区分大小写。详情与分页均保留 `logo`（可空的元数据 URL）、`categoryIds`、`languageCodes`。业务时间按亚洲上海时区写入，接口时间均为 Unix 毫秒，运行中的结束时间为空。

名称按字面子串查询，空白名称忽略。分类精确匹配字典名称或 ID，不存在时返回空页。国家和语言可用逗号分隔，每维最多 300 个非空键，同维取并集、跨维取交集。语言始终包含原始键的精确匹配。对 ISO 639-1 的两字母代码，通过 JDK 的 ISO 639 映射查找三字母代码，只在该代码已存在本地语言字典时增加匹配。例如 `zh` 可匹配 `zho`，`en` 可匹配 `eng`，不会把 `cmn` 归入 `zh`。

新接口成功时 HTTP 200，业务码 0、消息 `success`。非法参数、超限、记录不存在、未启用、并发同步等业务错误为 HTTP 200、业务码 500、`data` 显式为空。认证或授权失败返回 HTTP 和业务码 401 或 403，省略 `data`。响应适配和参数异常处理只作用于 IPTV 控制器，既有 AjaxResult 和任务中心接口保持原有契约。

## 同步数据与失败恢复

1. 手动及定时投递经 `IptvSyncService`。用带所有者令牌的 Redis 锁协调受理，业务任务、首次执行和唯一进行中日志同一事务创建。定时以计划时间去重。发生竞争时手动返回“同步任务正在执行中”，定时跳过并记录原因。一次执行使用固定的 `IPTV_SYNC` 和 `ONCE`，不由通用任务中心列举、控制、重试或推送 SSE。已有任务查询权限的用户在通用任务分页中以该类型筛选时，仍得到成功空页。任务及执行数据在数据库查询和分页统计时统一排除。
2. `IptvSnapshotLoader` 在写事务外经 Wrapper 和客户端读取 [iptv-org/api](https://github.com/iptv-org/api) 的六个固定文件，每份上限 16 MiB、10 万行。使用 `channels.json` 的 `id`、`name`、`country` 和 `categories`，按 `feeds.json` 的 `channel` 聚合去重和排序语言，从 `logos.json` 取同频道启用的 URL，有多个时取字典序最小者。仅在关联端点返回 404 且每条频道都有相应内联字段时兼容旧数据。
3. `categories.json`、`languages.json`、`countries.json` 分别形成独立字典。重复且相同的项合并，冲突、必填字段无效、异常空快照或无法读取时保留该组旧数据。成功读取后个别频道缺少关联允许空值。未收录的上游代码保留，孤立关联计入诊断。
4. 频道与两种关联在同一事务写入。字典分别提交。增量按业务键匹配，仅新增或更新有变化的内容，主表每批至多 500 行，关联每批至多 450 行。全量在验证通过后于同一组事务内清旧、重建、核对条数。全量可能改变本地 ID，跨次同步请以原始业务键识别。任一组失败会保留该组旧快照，其余独立组仍可提交，整次同步记为 `FAILED`。
5. 每次远程请求、分组写入及终态前检查取消、执行代次、租期和所有权。收到可重试的 5xx 后，等待前再次核对并续租，避免慢响应和等待耗尽同一租期。写入期间锁定日志与当前执行，事务失败或失主时回滚。恢复任务每 30 秒检查未结束的记录，将没有有效执行的遗留记录收敛为失败。任务本身不再自动重试。管理日志按端点记录耗时、条数、重试、缺项、重复和孤立计数，以及实际增改、跳过数量与脱敏错误。
6. 主键、频道业务键和三类字典列表通过受代理的 `IptvCatalogReader` 缓存。已提交的同步记录及变化版本共同组成缓存键，各节点在变更提交后读新版本，旧键在一小时后过期。事务内不读写缓存。重复增量零写、组回滚和全失败均不发布无效的新版本。

## 验收

用隔离 Redis 和空白业务库运行 `IptvRuntimeTest` 与 `IptvCatalogManagerTest`。前者会创建和删除测试数据及临时索引，默认使用临时 SQLite。仅对已完成升级的专属临时 MySQL 或 PostgreSQL 库设 `iptv.test.external-database=true` 并提供对应数据源。检查全量、重复增量、第二批写入失败、部分端点失败、并发、缓存、授权和撤权。结合 `IptvDisabledTest`、`IptvContractTest`、`IptvApiClientTest`、`IptvSnapshotLoaderTest`、`IptvSyncAdmissionTest` 和 `IptvTaskExposureTest` 验证默认开关、接口、请求边界和任务隔离。接口场景由 Apifox 维护。
