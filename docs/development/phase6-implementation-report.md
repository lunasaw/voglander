# 六阶段开发闭环实施报告

报告日期为 2026-12-17。历史本地证据基线为 `40081fb9b8cabc896064e51449ab2959c533dfc5`，当前提交到 `dev` 前的远端基线为 `2e6d73c5f1fe15774a8b5474ac97e0e5d1904065`，最终推送候选为 `f426ab15ccaa9facda513448847bbe60a4f0b8c7`。本报告把各组证据分开标注，避免把旧候选制品误写成当前 `dev` 制品。

## 1. 执行摘要

| 阶段 | 状态 | 证据 |
| --- | --- | --- |
| 阶段一 调研 | 已完成 | 读取项目入口、工作流、治理总账、接口与数据规则，核对当前工作树和候选 SHA，复查 SQLite、治理指纹、兼容性待决项与 Apifox 资产 |
| 阶段二 Check | 已完成 | 沿用已确认的五项 Check。没有发现需要改变外部 API、数据库迁移策略或协议时序的新决策点 |
| 阶段三 方案设计 | 已完成 | 当前候选已经包含 SQLite 结构契约、分阶段迁移、失败回滚、恢复重启和治理门禁实现。本轮对抗式复核未发现需要新增生产代码的缺口 |
| 阶段四 TDD 实施 | 已完成 | 历史本地基线 SQLite 相关 6 个测试类 60/60 通过。当前 `dev` 基线复跑同一范围并包含新增断言后为 70/70，兼容性回归修正后 116/116 通过。本轮只修正了 SQLite 测试夹具和媒体超时测试预期，没有修改生产 Java、SQL、配置或协议实现 |
| 阶段五 验收门控 | 已完成本地验收 | 历史基线 `gate.py full` 通过 17/17。当前 `dev` 基线 `gate.py full` 也通过 17/17，SQLite 放行模式为 70/70，兼容性选测为 116/116，隔离 Redis 后媒体建立测试 35/35。Python 门禁和选测器通过 |
| 阶段六 实施报告 | 已完成 | 本文件记录改动、测试、Apifox 只读核对、遗留风险和交付结论 |

本地结果达到“已完成本地验收，待远端或正式发布”。正式发布条件尚未达到。远端可信基准、正式 CI、正式 PR 验收、真实设备或媒体链路、同版 Apifox 场景回放和发布授权仍缺少证据。

## 2. 改动清单

本轮保留工作树已有修改，没有重置、覆盖、删除或提交这些修改。已有修改集中在开发技能、治理文档、工作流和 Python 门禁脚本，涉及以下文件。本轮额外提交的 Java 文件只有 SQLite 测试夹具和媒体超时测试预期修正，均位于测试目录。

| 文件组 | 改动类型 | 说明 | API、数据库、协议和媒体影响 |
| --- | --- | --- | --- |
| `.agents/skills/`、`AGENTS.md` | 文档与规则 | 补充开发入口、接口保护、治理债务和交付说明 | 不改变运行时行为 |
| `docs/development/governance-execution.md`、`workflow.md`、`skill-validation.md` | 文档 | 补充第五阶段总账、选测范围、治理复核和证据口径 | 不改变运行时行为 |
| `scripts/backend-regression/README.md`、`scope.py`、`test_scope.py` | 门禁脚本与测试 | 收窄选测清单校验和工作流路径策略 | 不改变业务 API |
| `scripts/governance/gate.py`、`test_gate.py` | 门禁脚本与测试 | 补充治理扫描和测试校准 | 不改变业务 API |
| `voglander-web/src/test/java/io/github/lunasaw/voglander/repository/config/SqliteHistoricalSafetyTest.java` | 测试夹具修正 | 保留当前契约要求的运行时历史键，使缺表拒绝断言在正确阶段执行 | 不改变运行时、数据库或 API 行为 |
| `voglander-web/src/test/java/io/github/lunasaw/voglander/service/live/impl/MediaPlayEstablishmentTest.java` | 测试期望修正 | 将无 RTP 超时场景改为先验证待对账回执和精确 BYE 确认，再验证配额释放与 FAILED 状态，避免把晚到 ready 误当成信令结束 | 不改变生产代码、HTTP、SSE、SIP 或媒体行为 |
| `docs/development/phase6-implementation-report.md` | 新增报告 | 记录本次六阶段闭环结果 | 不改变运行时行为 |
| `docs/development/sqlite-release-evidence-20261217.md` | 新增证据记录 | 记录 SQLite 放行模式、隔离副本、哈希、回读和证据边界 | 不改变运行时行为 |

本轮没有修改 `voglander-* /src/main`、`sql/`、接口快照、Apifox 数据或本地覆盖配置。`target/` 下的构建产物和门禁输出为运行生成物，没有纳入工作树。未跟踪的 `scripts/backend-regression/__pycache__/` 和 `scripts/governance/__pycache__/` 在开始时已存在，本轮保留未清理。

## 3. 测试结果

### SQLite 选测

命令使用 JDK 17，并停用用户级 Maven `jdk-1.8` profile。

```sh
JAVA_HOME=/opt/homebrew/opt/openjdk@17/libexec/openjdk.jdk/Contents/Home \
mvn -P\!jdk-1.8 -pl voglander-web -am clean test \
  -Dtest=SqliteSchemaInitializerTest,SqliteProtectionTest,SqliteHistoricalSafetyTest,SqliteBusinessTaskSchemaMigratorTest,SqliteImageSchemaMigratorTest,SqliteSchemaStartupTest \
  -Dsurefire.failIfNoSpecifiedTests=false -DskipITs -Dcheckstyle.skip=true
```

| 测试类 | 执行 | 通过 | 失败 | 错误 | 跳过 |
| --- | ---: | ---: | ---: | ---: | ---: |
| `SqliteSchemaStartupTest` | 8 | 8 | 0 | 0 | 0 |
| `SqliteHistoricalSafetyTest` | 25 | 25 | 0 | 0 | 0 |
| `SqliteImageSchemaMigratorTest` | 6 | 6 | 0 | 0 | 0 |
| `SqliteProtectionTest` | 4 | 4 | 0 | 0 | 0 |
| `SqliteBusinessTaskSchemaMigratorTest` | 10 | 10 | 0 | 0 | 0 |
| `SqliteSchemaInitializerTest` | 7 | 7 | 0 | 0 | 0 |
| 合计 | 60 | 60 | 0 | 0 | 0 |

覆盖内容包括版本级表、列、索引、唯一约束和外键，初始化哨兵，增量升级，分阶段失败，恢复后重启，重复升级，健康备份和恢复副本，旧数据与业务关联，SQLite 序列，缺省、开启、关闭和非法开关，非 SQLite 跳过以及 Bean 启动顺序。

### 治理与选测门禁

| 命令 | 结果 |
| --- | --- |
| `JAVA_HOME=... python3 -B scripts/governance/gate.py full` | 通过。AST 待复核 113，源码指纹 0，治理测试 17/17，420 条路由、226 个结构、69 组错误 |
| `JAVA_HOME=... python3 -B scripts/governance/test_gate.py -v` | 7/7 通过 |
| `python3 -B scripts/backend-regression/test_scope.py -v` | 30/30 通过 |
| `python3 -B scripts/governance/gate.py selftest` | 数据 4/4、API 11/11、选测器 30/30 通过 |
| `python3 -B scripts/governance/gate.py docs` | 通过，CODE-01 链接 543 |
| `python3 -B scripts/governance/gate.py sqlite` | 通过，SQLite 资源 30 个匹配，放行测试 4/4 |
| `git diff --check` | 通过 |

### 提交 `dev` 前的当前基线复跑

当前 `origin/dev` 为 `2e6d73c5f1fe15774a8b5474ac97e0e5d1904065`。使用同一 JDK 17、停用 `jdk-1.8` profile，并开启正式放行开关执行：

```sh
JAVA_HOME=/opt/homebrew/opt/openjdk@17/libexec/openjdk.jdk/Contents/Home \
mvn -P\!jdk-1.8 -pl voglander-web -am test \
  -Dtest=SqliteSchemaInitializerTest,SqliteProtectionTest,SqliteHistoricalSafetyTest,SqliteBusinessTaskSchemaMigratorTest,SqliteImageSchemaMigratorTest,SqliteSchemaStartupTest \
  -Dsurefire.failIfNoSpecifiedTests=false -DskipITs -Dcheckstyle.skip=true \
  -Dgovernance.sqlite.release=true
```

退出状态为 `0`。6 个测试类共执行 70 个测试，70 个通过，0 个失败，0 个错误，0 个跳过。首次执行发现 `SqliteHistoricalSafetyTest.upgradesKnownPreReleaseImageFootprintThroughInitializer` 仍删除当前契约要求的运行时历史键，导致先于目标缺表断言拒绝。已将夹具改为保留该键，再次执行 70/70 通过。该修正只改变测试前置状态，不改变生产行为。

`gate.py full` 的数据库扫描比较了 92 个 SQL 脚本，并确认 30 个 SQLite 资源匹配。构建日志存在已有代码的弃用 API 和 unchecked 操作提示，来源为 `RedisLockUtil` 与 `LocalCacheBase`。本轮没有新增生产代码，因此没有新增 unchecked warning。

当前 `dev` 基线的完整治理门禁再次通过 17/17，API 保护扫描为 420 条路由、226 个结构、69 组错误，数据库扫描比较 92 个 SQL 脚本并匹配 30 个 SQLite 资源。第一次直接运行未设置 `JAVA_HOME` 的命令因系统找不到 Java 退出 1，随后显式使用 JDK 17 重跑并通过。该环境问题未改仓库文件。

首次 Maven 尝试受用户级 `jdk-1.8` profile 和本机 JDK 27 影响，出现目标级别和 Lombok 处理器错误。停用该 profile、安装并使用 JDK 17、清理本轮模块构建产物后，同一选测完整通过。该环境修复没有改仓库文件。

### 兼容性待决选测

兼容性核对没有修改生产代码和外部行为。当前 `dev` 基线在隔离本地 Redis 6380 下执行 15 个类共 116 个测试，116 个通过，0 个失败，0 个错误，0 个跳过。范围覆盖级联登记边界、通道控制、GB Talk 租约和双通道信令、设备分页与 SQLite 时间边界、流代理生命周期、区域规则输入和媒体建立恢复。`MediaPlayEstablishmentTest` 单独执行 35/35，超时场景保留待对账回执，精确 BYE 确认后再释放区域配额。历史 56/56 结果仍保留为较早候选证据，不能替代本次 116/116 结果。

本次 116 项选测使用以下测试类：`MediaPlayEstablishmentTest`、`GbTalkContractTest`、`GbTalkLeaseTest`、`GbTalkSignalingTest`、`CascadeControlHandlerTest`、`ManagedCascadeAttemptHttpBoundaryTest`、`ManagedCascadeOfferWriteTest`、`DeviceManagerPageQueryTest`、`DeviceEntityPagingTest`、`DeviceUpdateTimeIntegrationTest`、`StreamProxyLifecycleTest`、`PushProxyLifecycleResultTest`、`ImageCollectionRegionRuleTest`、`ImageCollectionRegionControllerTest`、`RegionRuleResponseTest`。执行命令和原始日志保存在 `/tmp/voglander-compat-current-dev.log`。

| 测试类 | 执行 | 通过 | 失败 | 错误 | 跳过 |
| --- | ---: | ---: | ---: | ---: | ---: |
| `MediaPlayEstablishmentTest` | 35 | 35 | 0 | 0 | 0 |
| `GbTalkContractTest` | 4 | 4 | 0 | 0 | 0 |
| `GbTalkLeaseTest` | 2 | 2 | 0 | 0 | 0 |
| `GbTalkSignalingTest` | 7 | 7 | 0 | 0 | 0 |
| `CascadeControlHandlerTest` | 6 | 6 | 0 | 0 | 0 |
| `ManagedCascadeAttemptHttpBoundaryTest` | 4 | 4 | 0 | 0 | 0 |
| `ManagedCascadeOfferWriteTest` | 5 | 5 | 0 | 0 | 0 |
| `DeviceManagerPageQueryTest` | 11 | 11 | 0 | 0 | 0 |
| `DeviceEntityPagingTest` | 4 | 4 | 0 | 0 | 0 |
| `DeviceUpdateTimeIntegrationTest` | 2 | 2 | 0 | 0 | 0 |
| `StreamProxyLifecycleTest` | 7 | 7 | 0 | 0 | 0 |
| `PushProxyLifecycleResultTest` | 19 | 19 | 0 | 0 | 0 |
| `ImageCollectionRegionRuleTest` | 3 | 3 | 0 | 0 | 0 |
| `ImageCollectionRegionControllerTest` | 2 | 2 | 0 | 0 | 0 |
| `RegionRuleResponseTest` | 5 | 5 | 0 | 0 | 0 |
| 合计 | 116 | 116 | 0 | 0 | 0 |

首次包含该测试的组合因本机 6379 未启动出现 1 个 Redis 连接错误，该次不计为通过。错误已通过隔离 Redis 重跑消除，未修改项目配置。

## 4. 验收证据

### 候选和工作树

- 历史证据候选 SHA `40081fb9b8cabc896064e51449ab2959c533dfc5`
- 提交前 `dev` 基线 SHA `2e6d73c5f1fe15774a8b5474ac97e0e5d1904065`
- 最终推送到 `dev` 的候选 SHA `f426ab15ccaa9facda513448847bbe60a4f0b8c7`
- 原工作树开始时已有的 15 个修改文件和 8 个 `__pycache__` 文件保持不动。它们对应已有远端治理提交，本轮使用独立工作树避免重复提交
- 独立提交工作树只包含本报告、SQLite 证据记录和一个测试夹具修正
- 未提交凭据、数据库、覆盖配置或远端变更
- 本轮用户已明确授权直接推送 `dev`。不创建 PR，不合并，不部署，不发布

### SQLite

测试输出确认拒启时旧库行数保持 `users 2 -> 2`、`devices 1 -> 1`。恢复副本在两次启动后保留迁移历史、业务数据、角色关联和序列。严格 SQLite 测试 60/60 通过，未使用原始业务库做破坏性演练。

本轮又使用真实打包产物在 `/tmp/voglander-sqlite-release-evidence-20261217-run2/` 完成历史候选隔离副本演练，并在当前 `dev` 基线另外生成 `/tmp/voglander-sqlite-dev-release-evidence-20261217.ewNlL4/`。当前基线副本包含 `1.0.36` 和 `1.0.37` 迁移，健康库、`VACUUM INTO` 健康备份、故障副本和恢复副本均保留 SHA-256。故障副本只删除 `tb_cascade_channel`，恢复副本从健康备份复制后读取重启，`integrity_check=ok`，用户 2、设备 1、通道 1、任务 1、迁移历史 5 条、sequence 41，恢复前后摘要相同。非 SQLite 输入查询退出状态为 26。完整副本、哈希、退出状态和最终回读见 [SQLite 正式放行本地证据](sqlite-release-evidence-20261217.md)。

### 兼容性逐项核对

| 项目 | 原实现与真实调用者 | 当前实现与旧新行为 | 本轮证据 | 状态 |
| --- | --- | --- | --- | --- |
| 级联写入与转发 | `Cascade*Controller` → Assembler → Manager → Service/Repository。P3-S1 曾复现通道绑定、录像和信令路由的相似标识误判 | V52 仅批准对端登记。当前未把内部 offer 登记扩大为业务转发，旧字段、路由和时序保持 | `ManagedCascadeAttemptHttpBoundaryTest`、`ManagedCascadeOfferWriteTest`、`CascadeControlHandlerTest` 通过。真实跨站和 mTLS 未测 | 等待兼容性决策 |
| V32 Java 异常 | `GbTalkService` 与 talk Controller/HTTP 层是仓内调用者。外部 Java 二进制和反射调用者未知 | `TalkLease` 已拆席位和租约，`ResponseStatusException` 类型及 HTTP 映射保持 | `GbTalkLeaseTest` 2/2、`GbTalkContractTest` 4/4。外部 Java 调用者未核 | 保持旧行为，待外部证据 |
| V42 信令时序 | `GbTalkService.start/tick/finish` 在同一同步边界处理 INVITE、RTP 和 BYE | 当前保留同步锁和 callId 会话顺序，没有异步化 | 三轮双通道慢 INVITE/BYE 回环复现首路 181.37–185.14 ms 间隔，端口可复用。真实 SIP、迟到应答和自然超时未测 | 等待兼容性决策 |
| V25 同号重建 | `syncPushProxyOnlineStatus` 与 `syncStreamProxyOnlineStatus` 是状态写入调用者 | 当前按节点/ZLM 回读并仅在状态变化时更新，PushProxy 旧批量返回语义保留。内部标识和三库迁移未批准 | 53 项、7 项反例、6 项 ZLM 回环通过，但三库同秒同号重建仍有误写和保守拒写 | 等待架构决策 |
| V12 就绪发布 | `MediaPlayServiceImpl.establish`、Redis 注册表、SSE 和媒体协议 Handler | 预留、锁、ready、会话写入、引用和续约的旧顺序保持，失败收尾保持 | 隔离 Redis 6380 下 `MediaPlayEstablishmentTest` 35/35，包含无 RTP 超时、迟到 ready、精确 BYE 确认、RTP/BYE 回收和锁释放。真实设备、真实 ZLM 和跨实例回收未测 | 等待兼容性决策 |
| V13 拉流删除 | Controller → `StreamProxyBizServiceImpl.deleteStreamProxyWithTermination`，批删经 `StreamProxyManager` | 单删、批删和超时语义保持，未把远端失败改写为新响应 | `StreamProxyLifecycleTest` 7/7、`PushProxyLifecycleResultTest` 19/19，固定 ZLM 证据显示批删不调用远端、单删超时仍可能删行 | 等待兼容性决策 |
| N01 同值排序与 SQLite 时间回显 | `DeviceManager.getPage` 默认按 `createTime`，SQLite 查询使用 `applySqliteTimeRange` | 保持旧排序、时间编码、半开区间和 SQLite 文本转换 | `DeviceManagerPageQueryTest` 11/11、`DeviceEntityPagingTest` 4/4、`DeviceUpdateTimeIntegrationTest` 2/2。三方言同值页和微秒差异仍存在 | 等待兼容性决策 |
| N02 创建输入 | `ImageCollectionRegionRuleController` 绑定 `CreateCommand`，调用 Service/Assembler | 保留 `CreateCommand`、Capabilities、RulePage、默认 limit=50、错误码和空值语义 | `ImageCollectionRegionRuleTest` 3/3、Controller 2/2、`RegionRuleResponseTest` 5/5，独立 22/22。缺同版 Apifox 样例和外部 Java 消费者 | 等待兼容性决策 |

### Apifox 只读核对

通过 Apifox 真实项目读取，未写入任何资源。

| 资产 | 实际值 |
| --- | --- |
| 项目 | Voglander，项目 ID `6629203`，团队 ID `866299` |
| 主分支 | `main`，分支 ID `6336767` |
| 版本分支 | `main-outer`，分支 ID `8966670` |
| HTTP 接口 | 主分支分页返回 602 个，首批 500 个，定义状态为 `released` |
| 调试用例 | 252 个，其中默认用例 46 个，项目用例 206 个 |
| 测试场景 | 174 个，测试场景实例 0 个 |
| 自动化测试用例 | 当前列表返回 0 个 |
| 场景报告 | 最近报告含一个 5 步、15 条断言全部通过的场景，也含设备拒绝、ONVIF、媒体和图像场景的历史失败报告 |

Apifox 项目、分支、定义、调试用例和场景均能读取。项目统计摘要与分页接口返回的接口和场景数量存在不一致，已保留原始读取结果。当前没有候选 SHA、同版脱敏输入、原始字节 SHA-256 和真实候选环境之间的可追溯绑定，因此没有把 Apifox 读到的定义或历史报告标记为本轮业务通过。

### GitHub 和正式发布

当前工作树未执行远端 CI、正式 PR 验收、合并、部署或发布。用户已授权本轮将独立提交直接推送到 `dev`。正式发布所需的目标环境制品核对、健康备份、恢复演练、回滚入口和发布授权仍未形成回执。

## 5. 遗留项与风险

| 编号 | 当前状态 | 原实现和当前证据 | 影响与恢复条件 |
| --- | --- | --- | --- |
| SQLite 正式放行 | 代码和隔离副本证据完成，正式放行阻断 | 历史基线普通模式和 `governance.sqlite.release=true` 均为 60/60，当前 `dev` 基线放行模式为 70/70。两组真实打包 SQL 的健康库、备份、故障副本、恢复副本和 SHA-256 均已保留 | 需要真实候选制品摘要、目标环境备份恢复回执、维护者授权和发布前健康检查 |
| 远端 CI、PR、发布 | `dev` 直推已授权，远端 CI、PR、合并、部署、发布未执行 | 本轮只提交并推送到 `dev`，不创建 PR，不部署，不发布 | 需要远端检查回执、目标环境制品摘要和发布回滚入口 |
| 级联写入与转发 | 等待兼容性决策 | 原治理记录保留旧行为，当前候选未改变对外字段和时序 | 需确认真实消费者和信令时序后再实施，回滚为保持当前旧行为 |
| V32 Java 异常 | 等待兼容性决策 | 当前保持原 Java 异常语义，未知调用者尚未完成外部核对 | 需外部 Java 消费者证据和拒绝回读 |
| V42 信令时序 | 等待兼容性决策 | 本地双通道回环已复现慢信令影响，当前保持旧顺序 | 需真实 SIP 终端和跨实例时序证据 |
| V25 同号重建 | 等待兼容性决策 | 同步规则已确认，旧实现和当前实现仍可能误写同号重建记录，内部标识与三库迁移未获批准 | 需批准数据模型变化、迁移和回滚方案 |
| V12 就绪发布 | 等待兼容性决策 | 本地 Redis 隔离测试 35/35 通过，当前保留旧发布语义；真实设备、真实 ZLM、跨实例和 q-media 外部链路仍未核 | 需确认消费者期望、真实 Redis 分步失败、媒体会话回收和 SSE 时序 |
| V13 拉流删除 | 等待兼容性决策 | 本地确认部分删除路径在远端未确认时仍可能删除本地记录，当前保留旧结果 | 需 ZLM 实际远端确认、在线批删和超时映射证据 |
| N01 同值排序 | 等待兼容性决策 | 对照 SQL 增加稳定排序后可消除部分漏行，设备分页次级排序与 SQLite 时间回显仍待决定 | 需固定排序和时间编码的外部消费者证据 |
| N02 创建输入 | 等待兼容性决策 | 当前保留现有创建绑定、默认值和错误语义，Apifox 没有同版场景回放 | 需同版请求、响应、权限和拒绝后状态回读 |
| 治理指纹 | 按原编号保留待复核 | 原总账仍保留 31 个历史指纹及其原始判定，当前本地扫描得到 6 个源码指纹，门禁通过不能代替原编号的独立清退 | 每项需要原始失败、拒绝回读、状态回读、候选 SHA、执行器、复核人和授权记录 |
| Apifox 证据 | 部分完成 | 项目和主分支可读，接口和场景资产存在，自动化测试用例列表为空，报告存在历史成功和失败混合结果 | 需要同版脱敏副本、原始字节 SHA-256、候选环境、权限、错误和状态变化 |

## 6. 交付结论

**已完成本地验收，待远端或正式发布。**

本结论基于历史基线 SQLite 放行模式 60/60、当前 `dev` 基线放行模式 70/70、当前兼容性选测 116/116、隔离 Redis 媒体建立 35/35、治理门禁 17/17、Python 选测和门禁自测通过。正式发布、远端可信基准、Apifox 同版回放、真实 SIP/ZLM/设备媒体链路和未决兼容性项目仍需按原编号补证。本轮只将交付提交推送到 `dev`，没有创建 PR、合并、部署或发布。
