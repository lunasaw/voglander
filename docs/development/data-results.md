# DB-01 与 LOCK-01 验证记录

**V01 仍为独立 P0。受影响的 SQLite 旧库升级和发布禁止放行。** 在非空临时数据库删除 `tb_cascade_channel` 后，实际启动初始化器使用户数从 2 降为 1，设备数从 1 降为 0。逐行对比确认两条自定义记录丢失。对备份副本执行恢复后，两张表的记录与启动前一致。范围仅限本次新建的临时文件，未接触真实数据库，不能推断线上曾丢失数据。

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
