# PostgreSQL 基础库初始化回归

`sql/voglander-postgresql.sql` 是**空库初始化**，不是升级脚本。它在一个 PostgreSQL 事务内运行，无 `DROP TABLE`；对已初始化的同一 schema 再运行会失败，已有数据不受影响。生产首次启动应通过部署秘密配置 `voglander.bootstrap.admin-password`（至少 16 个字符），不要保留仓库的本地默认密码。

基础脚本已经包含 1.0.9 任务与图像资产、1.0.10 菜单结构；首次安装从之后的迁移继续，已有数据库按实际版本迁移。当前 dev 后续迁移验证顺序：1.0.11、1.0.12、1.0.13、1.0.15。天眼 1.0.16 属于独立开发 PR；测试工具可以附加它，不会把它隐含进基础库。

在一台**独立回环测试实例**已有 PostgreSQL 服务和 Python psycopg 3 的情况下：

```bash
VOGLANDER_BOOTSTRAP_TEST_DSN='host=127.0.0.1 port=25436 dbname=postgres' \
  python3 scripts/postgresql/verify-bootstrap.py
```

参数可追加待发布的 PostgreSQL 迁移文件。脚本使用随机 schema，验证后清理。覆盖：原生 SQL 执行、默认管理员哈希与权限、菜单种子及序列、设备与部门索引、任务 `retryable` 原生 BOOLEAN、后续迁移及已有数据的失败回滚保护。不代替应用/API、真实设备或容量验收。
