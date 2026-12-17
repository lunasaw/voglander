# SQLite 正式放行本地证据

本记录对应候选 SHA `40081fb9b8cabc896064e51449ab2959c533dfc5`，分支为 `codex/phase5-governance`。验证只使用隔离临时副本，没有打开或写入项目原始业务库，也没有执行推送、PR、合并、部署或发布。

## Maven 选测

执行器使用本机 JDK 17，并停用用户级 Maven `jdk-1.8` profile。

```sh
JAVA_HOME=/opt/homebrew/opt/openjdk@17/libexec/openjdk.jdk/Contents/Home \
mvn -P\!jdk-1.8 -pl voglander-web -am test \
  -Dtest=SqliteSchemaInitializerTest,SqliteProtectionTest,SqliteHistoricalSafetyTest,SqliteBusinessTaskSchemaMigratorTest,SqliteImageSchemaMigratorTest,SqliteSchemaStartupTest \
  -Dsurefire.failIfNoSpecifiedTests=false -DskipITs -Dcheckstyle.skip=true
```

退出状态为 `0`。六个测试类共执行 60 个测试，60 个通过，0 个失败，0 个错误，0 个跳过。覆盖初始化、版本结构、迁移历史、增量迁移、失败回滚、恢复重启、重复启动、业务数据、关联、SQLite 序列、开关缺省和非法值、非 SQLite 跳过及 Bean 启动顺序。

同一选测另加 `-Dgovernance.sqlite.release=true` 执行，退出状态仍为 `0`。`SqliteProtectionTest` 的正式放行断言实际执行，并输出 `changed=false users=2->2 devices=1->1` 和 `release mode active`。

独立 Surefire XML、日志和退出状态保存在以下临时证据目录。

`/tmp/voglander-sqlite-release-evidence-20261217-run2/reports/`

`/tmp/voglander-sqlite-release-evidence-20261217/maven-sqlite-verified.log`

`/tmp/voglander-sqlite-release-evidence-20261217/maven-sqlite-verified.exit`

## 隔离副本演练

测试输入取自真实打包产物 `voglander-repository/target/classes/db/voglander-sqlite.sql` 和 SQLite 增量脚本。隔离库写入脱敏测试用户、设备、通道、任务、迁移历史和 sequence 行。

| 副本 | 操作 | SHA-256 | 结果 |
| --- | --- | --- | --- |
| `healthy-packaged.db` | 打包基线和 11 个增量脚本 | `7ac9ac2f82cbb79607820fd4eeb6f17ca2ea85bedf4ec8731177ef4841476eb1` | `integrity_check=ok`，用户 2、设备 1、通道 1、任务 1、sequence 41 |
| `healthy-backup.db` | 对健康库执行 `VACUUM INTO` | `55c286f310398f04cf6962cfc9e031fa43596d1eeccc86e609df407a363f8055` | 健康备份生成成功 |
| `fault-copy.db` | 仅在副本删除 `tb_cascade_channel` | `2aaa521339c70d9ef90904463018e56dc0fcf0f41f9119d59dd109d9af827c04` | `integrity_check=ok`，核心表缺失，原业务行和历史仍在 |
| `recovered-copy.db` | 从健康备份复制恢复，再重复执行全部增量脚本 | `9b71245e99d8a262f4d33851c0f0abef27b73b2fb4d143103f99476cadfe3681` | 核心表恢复，数据、历史和 sequence 保持，重复脚本退出状态均为 0 |
| `non-sqlite.dat` | 非 SQLite 输入 | `1392877e0a2f64560ca2895c670ed7223a16900dda5091e0b8568bcfbc52ff8b` | SQLite 查询退出状态 26，未进入业务库路径 |

完整命令、退出状态、查询回读、哈希和副本均保存在 `/tmp/voglander-sqlite-release-evidence-20261217-run2/`。其中 `commands-final.log` 是去除探查错误后的最终命令状态记录，`*-query-corrected.txt` 是最终有效回读，`schema-inventory.txt` 记录 user_version、application_id、39 个用户表、唯一索引、迁移历史和外键。

`healthy-backup.db` 是本次隔离演练的回滚点。故障副本未回写健康库，恢复副本通过复制该回滚点重新启动验证。

## 证据边界

本地代码和隔离副本证据已完成。正式放行仍需要真实候选制品摘要、目标环境备份和恢复回执、发布授权以及正式环境健康检查。临时目录中的首次探查曾产生语法错误和错误路径输出，已单独保留，最终结论只采用 `*-query-corrected.txt` 和带退出状态的命令记录。
