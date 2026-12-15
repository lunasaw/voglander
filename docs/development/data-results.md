# DB-01 与 LOCK-01 验证记录

**V01 已完成本地修复及独立复验，受影响的 SQLite 旧库升级和发布仍未放行。** 见[第五阶段组合制品复核](#第五阶段组合制品复核)。 原版在非空临时数据库删除 `tb_cascade_channel` 后，实际启动初始化器使用户数从 2 降为 1，设备数从 1 降为 0。逐行对比确认两条自定义记录丢失。对备份副本执行恢复后，两张表的记录与启动前一致。范围仅限本次新建的临时文件，未接触真实数据库，不能推断线上曾丢失数据。

## 执行入口

在仓库根运行，使用 JDK 17、Maven、Python 3，锁测试还需 PATH 中的 `redis-server`。临时数据库路径由 JUnit 分配。Redis 子进程只绑定本机随机端口，独立临时目录、一次性口令，关闭快照和 AOF。启动失败、依赖缺失、XML 缺失或跳过均无法放行。无需也不接受业务库 URL。

```sh
python3 -B scripts/governance/data/check.py selftest
python3 -B scripts/governance/data/check.py scan --base 75f4d6ee
python3 -B scripts/governance/data/check.py sqlite
python3 -B scripts/governance/data/check.py release
python3 -B scripts/governance/data/check.py locks
python3 -B scripts/governance/data/check.py locks-strict
mvn -B -ntp -pl voglander-repository -am -Djacoco.skip=true -DskipTests package
python3 -B scripts/governance/data/check.py scan --base 75f4d6ee --jar voglander-repository/target/voglander.jar
```

日常 PR 的 `--base` 使用受信任的比较提交。涉及已打包资源时加 `--packaged` 核对 Repository 的 `target/classes`，发布时以 `--jar` 核对实际 Repository JAR。只运行 package 命令不执行测试。SQLite 发布前必须独立执行 `release`，非零退出停止升级和分发，保留候选 SHA、受影响版本、报告、备份校验及恢复记录。生产策略修复另案审批。保留数据测试通过后仍需按[数据规范](data-rules.md)排除非空库进入重建路径，并复核各受影响版本。

## 本轮实测

业务代码取自 `git archive 75f4d6ee`，另复制本轮测试、门禁脚本和 Web 测试 POM。macOS、Corretto 17.0.21.1、Maven 3.10.2、Redis 8.12.2。因本机默认 Maven 镜像不可用，使用临时 settings 和隔离 Maven 缓存。每个行为命令先清除本类旧 XML，按具体方法执行。成功时复用 [focused.verify](../../scripts/backend-regression/focused.py) 对账，失败时核对本轮 Surefire 失败明细。下表均无跳过和执行错误。

|命令|实跑 / 通过 / 失败|退出码|观察|
|---|---|---|---|
|selftest|4 / 4 / 0|0|DDL 增量、引号及可执行注释、SQL 清单及内容、Redis 测试保留标签|
|scan|86 份 SQL|0|原脚本无增加或删除，三种方言均有迁移目录|
|package、scan --jar|28 份资源|0、0|打包约 24 秒，SQLite 初始化与迁移资源路径和原始字节匹配|
|sqlite|4 / 4 / 0|0|约 8 秒。复现 V01 与 V02，恢复及正例通过，诊断成功不代表数据安全|
|release|4 / 3 / 1|1|约 6 秒。缺哨兵启动后的记录差异触发 DB-01 V01|
|locks|4 / 4 / 0|0|含编译约 39 秒。诊断确认 V04、V05，令牌与事务完成回调正例通过|
|locks-strict|4 / 2 / 2|1|约 17 秒。锁所有权和事务完成前释放各触发一次 LOCK-01|

[SQLite 测试](../../voglander-web/src/test/java/io/github/lunasaw/voglander/repository/config/SqliteProtectionTest.java) 直接调用生产初始化器及迁移器。空库比较 37 个业务表、重启前后的结构与两张表全行。旧版 1.0.8 使用现有结构夹具，在任务迁移中途注入失败，验证 DDL 回滚和原行保留，再走正常升级和重启。验证 SQLite 完整性、外键及设备和用户唯一索引存在。V02 保留哨兵、删除用户表并加等量无关表，启动仍被接受，仅报告。V03 用非默认数据及恢复副本补充已有空表测试。

[锁测试](../../voglander-web/src/test/java/io/github/lunasaw/voglander/repository/config/LockProtectionTest.java) 使用真实 RedisLockUtil 和 RedisCache，独立 StringRedisTemplate。V04 首个持有者未到期，第三方先抢锁失败，RoleManager.roleInternal 等待超时，第三方随即取得同一把锁。V05 用真实 MyBatis-Plus UserRoleMapper 和 SQLite 事务验证替换角色。事务内可见新值、另一连接仍见旧值时竞争者已经取得锁。继续回滚和提交，回读分别为旧值和新值，提交后角色缓存键不存在。正例覆盖租期交接时旧令牌释放失败、事务完成回调前拒绝竞争。锁测试单独使用 `governance-redis` 标签，只在有隔离依赖的专门选测中执行，未给既有测试添加标签。首次运行发现方法参数会令选测 XML 名无法解析，改用测试字段注入临时目录后重跑，保持既有对账标准。

## 边界

- [SQL 扫描器](../../scripts/governance/data/check.py) 对比同文件的显式 DROP、TRUNCATE 语句多重集合，检查缺失和空脚本。独立审查发现的单引号目标混淆与 MySQL 可执行注释遗漏已补正例、反例。动态 SQL、复杂方言、条件删除和迁移语义仍需审查。未执行 MySQL 或 PostgreSQL 升级。
- SQLite 演练覆盖合成数据和已有历史结构，未验证所有表列、约束和历史版本。没有启动完整 Spring 应用。实际部署备份、恢复环境和候选发布批准均需独立确认。
- 锁竞争通过串行受控交错重现，未模拟跨主机故障、Redis 集群或全部缓存重填时序。V04/V05 随后按 B1 治理，以严格模式通过和业务回读为退出条件，详见[审计承接表](audit-map.md)。

## 第五阶段 SQLite 修复验证

本地首次安装提交为 `90ab8c365e30b49b8edeb3a640f81282d0dc8d90`。用户授权仅该次提交。生产和测试候选由该提交叠加 16 个文件标识，按仓库相对路径排序的 SHA-256 清单摘要为 `55ec19c2a0d0f880a38e3fbc50f0f01a7fdd59fcb4b21cacba65cf40cfb054c4`。私有证据包为 `phase5-p0`。未把基准提交当作生产候选 SHA。

### 变更范围

- [初始化器](../../voglander-repository/src/main/java/io/github/lunasaw/voglander/repository/config/SqliteSchemaInitializer.java)在同一连接和事务中确认空库并执行全量脚本。已有对象、视图或内部残留时不进入重建。已知旧库仍依次执行任务、图像和运行设置迁移。拒绝未授权的旧导出删除时不再提前创建历史表。
- [结构核对](../../voglander-repository/src/main/java/io/github/lunasaw/voglander/repository/config/SqliteSchemaContract.java)使用独立的空内存库解析随包 SQL。核对已知版本所需的表、列、主键、索引归属、唯一性和列序，检查运行设置与级联表的约束声明。拒绝未识别的 user_version、application_id、迁移记录和表、视图或索引的命名冲突。旧版本没有登记后续全部增量，首次接入时以已存在的后续对象和依赖判断。首次完整校验通过后，在运行设置事务中向已有 schema_migration_history 表登记 1.0.35-cascade-media-lifecycle。此后缺末表也须拒启。对尚无该记录的旧库，完整缺失的最后一组与未升级版本可能无法区分。不能据此恢复已丢失的业务数据。
- 主初始化器启用时，六处启动写入通过[可选依赖](../../voglander-repository/src/main/java/io/github/lunasaw/voglander/repository/config/RequiresSqliteSchema.java)等候校验。关闭或非法值维持原先独立迁移的行为。图像和 ONVIF 三份 SQLite 迁移只补缺失角色菜单关联，避免重放同一授权时消耗自增序列。未改表结构、其他方言、API、已有发布断言或基线。
- 恢复前停止写入，保护原数据库和配套 WAL 文件，核对可用的健康备份与版本。先恢复到新文件，核对摘要、表结构、业务行和关联，执行完整性及外键检查，验证两次启动。未知差异先诊断或补专门迁移。禁止直接用旧版启动损坏库。切换和发布另行授权。

### 候选实测

|证据目录|结果及限制|
|---|---|
|red、red-order、red-variants|原版错误包括缺哨兵重建、空残表重建、结构误判、独立 Bean 提前写入及重放消耗序列。各组选中 11、7、5，失败 10、1、4|
|red-review、red-export|首版候选另复现 8 个失败，包括未知版本、同名冲突后才拒启、未授权导出迁移留下历史表和 ONVIF 重放消耗序列。已补回归|
|qa、red-pre-release|独立 Spring 启动探针判首版不通过。预发布库完成升级后仍保留两张旧表，配置表损坏会被错误重建。后续版本对象和迁移历史已纳入判断，新增原路径及缺末表的拒绝断言|
|green-3|[历史数据](../../voglander-web/src/test/java/io/github/lunasaw/voglander/repository/config/SqliteHistoricalSafetyTest.java)、[启动顺序](../../voglander-web/src/test/java/io/github/lunasaw/voglander/repository/config/SqliteSchemaStartupTest.java)、初始化器、任务、图像共 55 方法，55 通过，失败、错误、跳过均 0。通过 focused.verify。六个写入者分别先注册。覆盖开关缺省、开启、关闭、非法值、无数据源及 H2 跳过。真实应用连接池及 JDBC URL 对日志模式的影响不在该轻量 Spring 验证范围内|
|sqlite-3、release-3|普通与严格各 4/4。严格标志已生效，缺哨兵拒启，用户 2→2，设备 1→1。V02 等量替表另由拒绝断言核实|
|clean-base/artifacts、full-3|治理选测各 17/17。源码和字节码扫描逐字节相同，239 个指纹、248 次命中，新增、扩大、移位、清退均 0。API 结构与运行探针摘要逐字节一致|
|package-3、recover-3|Repository JAR SHA-256 为 `a5805842097492501848571782499c67e539371547ce1e3a8b3ad1076cac50cc`。86 份 SQL、28 份打包资源核对通过。直接加载该 JAR，七个故障副本均拒启，结构和逐表数据未变。各自从健康备份恢复到新文件，两次启动后 37 张业务表、迁移历史及内部序列一致，完整性和外键检查通过|
|qa-3|独立执行器在另一份本地克隆核对清单及每个文件，独立实跑 55/55、严格 4/4，失败、错误、跳过均 0。用真实 Spring Boot 初始化、任务、图像、Pragma、ONVIF 组件验证预发布库升级及健康重启。删除配置表后，有无最新迁移键均拒启。关闭 WAL 的合成库文件在拒启前后逐字节一致|

结果来自本机隔离库，未接触生产数据。未验证全部历史部署、真实生产备份、整应用启动、远端 CI 和正式发布。

## 第五阶段组合制品复核

在相同 JDK 17、Maven 和独立依赖仓库中比较首次安装提交与后续业务组合。Web 可执行包 SHA-256 为 `e9095b4336363ed9c50df5b97475dc01f426c0a90351173398ca5c7665f80f65`。213 个外部库的文件名与字节逐个相同，6 个项目模块名称相同。V20 使用的 PostgreSQL 42.7.3 驱动仍在包内，仓储实际编译类引用 PSQLException。组包命令跳过测试，未作为测试结果计数。

- 提取内嵌仓储并逐字节核对独立模块产物。SHA-256 为 `e3eab6dbeebd59cadde13c30185726fea5c8026d5fa7e9c0f9d5e640f460c5db`。scan --jar 核对 86 个 SQL 文件及 28 个 SQLite 资源。
- 同版 release 四个方法全部实跑通过，XML 证实严格模式生效。从提取的 JAR 加载初始化器，复用 P0 已验的恢复探针。缺哨兵、缺其他表、等量替表、缺列、缺唯一索引、同名非唯一索引和任务结构残缺七组均拒绝启动，结构及逐表数据不变。分别恢复健康备份，连续两次启动后业务数据、迁移历史和内部序列相同，完整性检查通过。
- 仅使用合成库及隔离依赖。该结果不覆盖客户现场数据、部署配置或线上恢复。正式发布仍需核对实际发布候选及备份。
