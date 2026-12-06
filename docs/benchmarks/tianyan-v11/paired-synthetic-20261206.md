# 天眼 V11 合成演练：配对验收阶段报告

**结果：核心合成闭环通过，完整验收部分通过（10 项 PASS，3 项 NOT_VERIFIED，0 项 FAIL）。** 不代表真实地图服务、真机录像、三库应用联调或发布验收通过。未合并天眼实现，未发包。

| 项目 | 验证结果 |
| --- | --- |
| 固定前后端 | 后端 [PR #128](https://github.com/lunasaw/voglander/pull/128) 应用代码提交 `f428371447e62ff63abefe66f83bfe75ab1bb4bc`（代码树 `57c2310f`，本机同树提交 `120968de`，只读 JAR SHA-256 `0111d4417b85b5ecd8356ecdc80af78488f80ac692ab1d870d83d47746083a31`）；前端 [PR #43](https://github.com/lunasaw/voglander-vben-frontend/pull/43) `e0415b5f84ca8a0aeeb73a4e0b7cd1ff16404a9e`（代码树 `16ac5870`，本机同树 `71513657` 的 production build）。DB smoke / 文档所加后续提交不变更运行时代码。 |
| 环境 | JDK 17、SQLite 3.49.1、隔离 Redis、浏览器 Chromium 158.0.8127.107，前端同源本机反代。两个真实本机登录身份、A/B/C 合成机位，不访问真实地图服务。 |
| 区域与授权 | 地图数据接口返回三处合成机位；同键创建不重复，改请求返回 409；第二账号对任务、时间轴、停任务、SSE 和媒体资源的跨账号请求被拒绝。 |
| 实时与历史 | 存在真实 BizTask 运转；A→B→C→空档→A、按时间翻页无重复、断线通过旧游标续接。独立隔离测试：杀进程后重新启动 Spring JVM，已有两条观测保留，任务续写到五条，旧游标先补发再 ready。 |
| 证据帧 | 3 张截图、3 段 MP4 都解码并匹配 A 红／B 蓝／C 绿；Capture UTC 严格绑定观测。正式 Chromium 登录、选区、开任务、点回看，真实渲染截图和录像帧（图 [91,0,0]／视频 [92,0,0]）；1440/390 双尺寸、无横向溢出。这里只是固定合成片段，不证明同一机位不同真实 UTC 段索引。 |
| 模式与停止 | 驾车／步行请求模式分开、供应商关闭时返回不可用且不画线；终止状态 STOPPED/DONE，终态之后未新增观测。主报告不把路由模式验证当作真高德算路。 |
| 三库迁移烟测 | [SQLite、PostgreSQL、MySQL CI](https://github.com/lunasaw/voglander/actions/runs/47669837062) 通过。覆盖同迁移应用两次、事务回滚、按主体过滤与重复游标约束；不代表 MySQL/PG 的完整应用或压力验收。SQLite 实际应用和双仓浏览器见上。 |

## 复跑与剩余门槛

按 [PR #127 的复跑脚本](https://github.com/lunasaw/voglander/pull/127)，使用固定构建、隔离平台账号和 V11 自动样本，启用 `TY_CHECK_ROUTE_MODES=1`，并且配置 production 同源 Chromium 回合；`python3 docs/contracts/tianyan/v1/check_contract.py` 只测契约。浏览器超时导致的早期失败分别修正了跟踪面板未打开、只加载 metadata 的媒体必须先开始播放两项 QA 前提。异常状态被转换为 200、未授权 SSE 的协商问题则修在产品后端，并重新跑过负向用例。

下一轮必须验证：固定 UTC 同机位两段录像、晚到与实际录像空窗；MySQL/PostgreSQL 启动后完整 API 联调、Redis 故障和资源回收/压力；真实高德底图及有向步驾路线、真实浏览器邻区 59/60 秒、锁定及晚到重播；发布回滚和部署限制。无授权真机、跨区环境时仍单独标记未验证，不能用合成数据替代。全程不使用真实人员或车牌，不泄露登录、签名或地图凭据。
