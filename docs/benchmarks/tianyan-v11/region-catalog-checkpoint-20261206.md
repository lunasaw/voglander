# 天眼 V11 行政区划接入阶段验收

日期：2026-12-06 UTC。**阶段通过，非发布验收；未合并。**

| 验收项 | 结果与范围 | 可复核证据 |
|---|---|---|
| 部署目录 | 可显式启用本地省、市、区目录，含直辖市直接下钻；版本冲突返回 409；地区目录不授予机位或任务权限；默认保留合成目录。 | [实现与操作说明（#130）](https://github.com/lunasaw/voglander/blob/ff3243e81fda129c999ce49513469e6bb8524680/docs/acceptance/tianyan/region-catalogue.md)、13 项 Maven 定向测试与真实 SQLite + Redis HTTP 复验 |
| SQLite 配对 | 合成场景 12 项通过，真实 Chromium 1440／390 两宽，截图和录像帧有一致性证据，跨账号与空录像窗口做了断言。默认目录回归，不等于全国数据浏览测试。 | [Actions 与原始 JSON、截图](https://github.com/lunasaw/voglander/actions/runs/47676600136) |
| MySQL 应用 | 真实 MySQL 中 11 项合成场景通过；不包含浏览器。 | [Actions 与原始 JSON](https://github.com/lunasaw/voglander/actions/runs/47676600088) |
| PostgreSQL 应用 | 较早候选在 PostgreSQL 17.11 通过 11 项；已把同一类应用验收移入固定版本 CI。新候选结果不沿用旧结论。 | [PostgreSQL workflow](https://github.com/lunasaw/voglander/blob/54ac85204cd92e7c023bbbffd6aa03574c7ba176/.github/workflows/tianyan-postgresql-e2e.yml)、[原生 PG 初始化修复 #129](https://github.com/lunasaw/voglander/pull/129) |
| 长稳 | 原独立短测不是长稳，旧云机未保存报告。独立 runner 用更早后端 3d0975b 先做 4 机位／20 路事件 SSE 30 分钟，再做 50 个合成事件源；以报告内资源回收、账号隔离、无缺无重为准。不是视频并发。 | [串行长稳 CI](https://github.com/lunasaw/voglander/actions/runs/47676092263) |
| 正式目录与路线 | 未装载部署方合法授权的正式行政区目录。未实测服务端高德步行／驾车返回；合成路线模式检查和浏览器底图验证不能替代。 | [来源和使用限制](https://github.com/lunasaw/voglander/blob/6a09d6b9f64e37043d1f1faf24d37885fa67336d/docs/architecture/tianyan-region-catalog-provenance.md) |

固定前端 `78b7a8759bc7743f940862bd12860339f788c452`、区划后端 `ff3243e81fda129c999ce49513469e6bb8524680`，PostgreSQL stock bootstrap `6bb341bf2de9beeffc044244db17ed9e35149e73`。复跑从对应 Actions 的固定 checkout 开始，分别执行 `scripts/tianyan-db/sqlite-paired-ci.sh`、`scripts/tianyan-db/mysql-application-ci.sh` 或 QA 的 `scripts/tianyan/postgresql-ci.sh`；使用临时数据库和合成媒体，不配置任何生产 secrets。路线必测应在有批准服务端配置的独立环境中启用 `TY_REQUIRE_ACTUAL_AMAP_ROUTES=1` 并保存报告。