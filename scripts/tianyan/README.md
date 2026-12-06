# 天眼 V11 双仓验收入口

仅运行在专用回环演练实例，且只使用申请人预先创建的隔离测试身份与 A/B/C 合成素材。不要对真实租户、设备、车牌、人员运行。脚本不会创建、修改测试账号，不把 token 放进 URL，不连接真实高德。后端完整发布签字还需 PR #124 G1–G5 的独立证据。

## 最小复跑

依赖 Node ≥20、FFmpeg（libx264/drawtext），浏览器回合另需一个已安装的 Playwright 及固定 Chromium。先核对双方 Git 版本并用该源码构建 app；不能把任意填写的 SHA 当作已经核实的构建身份。

1. 在隔离覆盖配置中启用后端日志/媒体清理监控和本机 Redis（若当前构建依赖既有任务引擎）；UI 使用生产构建，通过本机同源代理连接对应后端。激活演练配置：
   `--voglander.tianyan.enabled=true --voglander.tianyan.actor-ids=1,2 --voglander.tianyan.sample-period-seconds=2 --voglander.task.enabled=true --voglander.task.runtime-enabled=true`。
   账号 ID 按本机数据库调整。必须是真正不同的两个平台用户，不是给同一用户签两枚 token。
2. 用两个测试身份通过平台登录分别取得 bearer token，在当前 shell 安全地提供环境变量 `TY_OWNER_TOKEN`、`TY_OTHER_TOKEN`。不要把真实凭据或登录响应贴进报告。浏览器验收用一个同样只授权演练范围的测试身份，提供 `TY_BROWSER_USER` 和 `TY_BROWSER_PASSWORD`，不将其写入文件。
3. 运行：

```bash
node scripts/tianyan/paired-acceptance.mjs --self-test
node scripts/tianyan/make-fixture-media.mjs /tmp/tianyan-v11-media
export TY_BASE_URL=http://127.0.0.1:8080
export TY_BACKEND_SHA="$(git rev-parse HEAD)"   # 必须在实际后端源码工作树取得
export TY_REPORT=/tmp/tianyan-v11-reports/sqlite/api.json
node scripts/tianyan/paired-acceptance.mjs
```

• 初始默认档位使用实现自带的广州 A/B/C 合成循环（A 红、B 蓝、C 绿），不需要公开测试写入端点。验证并发同幂等键、角色隔离、SSE 断开续接、A→B→C→A、未命中无坐标、历史分页、相机末次截图、截图和视频真实解码、UTC 证据窗、停止后无新增观测。后端可能阶段性尚未提供其中一些接口，失败就是门槛未过。
• 如果同时提供下列项，会走实际前端控件和 Chromium 画布解码。不要打开公网应用 URL。同源证据图片需允许本机画布读取；若 production build 路由以 Hash/环境路径部署，请使用对应端口并配置应用路径。

```bash
export TY_BROWSER_ORIGIN=http://127.0.0.1:8090
export TY_FRONTEND_SHA="$(git -C /path/to/actual-frontend rev-parse HEAD)"
export TY_BROWSER_MODULE=/path/to/already-installed/playwright/index.mjs
export TY_BROWSER_EXECUTABLE=/path/to/pinned/chromium
export TY_BROWSER_ARTIFACTS=/tmp/tianyan-v11-reports/sqlite/browser
node scripts/tianyan/paired-acceptance.mjs
```

可覆盖 `TY_BROWSER_LOGIN_PATH`、`TY_BROWSER_TY_PATH`（默认 `/tianyan`）、`TY_BROWSER_LOGIN_USER_SELECTOR`、`TY_BROWSER_LOGIN_PASSWORD_SELECTOR`、`TY_BROWSER_LOGIN_SUBMIT_SELECTOR`、`TY_BROWSER_CONFIRM_STOP_SELECTOR`。Vben 正式登录看门禁，不绕过；脚本只测试两个专用账号，不查第三方账户。默认不关闭 Chromium sandbox；若明确是本机 CI 隔离进程且其运行器要求，可设置 `TY_BROWSER_NO_SANDBOX=1`。

• `TY_CHECK_ROUTE_MODES=1` 打开按目标类型的本地参考线契约：车辆 DRIVING，人员 WALKING，有向 C→A 防反向复用，UNAVAILABLE/PENDING 不造直线。该通过仍不代表真实高德在线通过。要验真实路线，在隔离服务端配置有权的高德 Web 服务 API Key（不是 JS API Key 或安全码），用 TY_REQUIRE_ACTUAL_AMAP_ROUTES=1 运行。此时必须实际返回 A→C、C→A 的驾车及 A→B 的步行几何；空线或 UNAVAILABLE 为失败。不要把凭据、签名或请求 URL 贴进报告。
• **固定时钟增强**：新实例启用 `--voglander.tianyan.fixed-fixture-enabled=true`，并给 runner 设置 `TY_FULL_FIXTURE=1`。C +50 秒应只有截图、返回 NO_RECORDING 且没有播放地址；A 起始和返回分别解码红、黄片段并匹配固定 UTC；晚到 B 的接收时间晚于返回 A，却不替换 B 的较新证据。不需要预先提供证据 ID，也不使用任何写入测试 HTTP 端点。MySQL/PG 需先应用 Tianyan 1.0.16 与 1.0.17 迁移。
• `TY_CHECK_MAP_FOCUS=1` 可附加验证地图工作台无平台顶栏、返回平台恢复顶栏，仍使用真实登录。截图等待至少三个时间轴节点。
• `TY_REGION_CODE` 默认为 `440100`；本夹具断言只接受 A/B/C，不能直接用其它区域的数据。每个数据库单独运行并保存独立报告，复跑前清理旧工作台任务及隔离浏览器状态。

脚本默认超时 50 秒，媒体每次下载至多 8 MiB，不接受签名跳转；所有输入、响应错误和签名不会被刻意打到报告。负向断言只验证同一已创建演练任务/证据在另一个测试身份下不可访问。不扫描公开站点，不猜测或遍历资源 ID。

## 结果与覆盖边界

| ID | 直接证据 | 不代替 |
| --- | --- | --- |
| E1-API | JSON 响应身份/幂等/任务状态，SSE 可重新消费新 observation，历史无重复 | 故障注入下 Outbox、Redis、限流、撤权、所有 DB 并发 |
| E1-MEDIA | 机器解码截图/录像颜色，与返回的 Capture UTC 以及时间窗比较 | 物理设备生产回放、实际多轨录像设备兼容；自动循环不证明同机位跨 UTC 片段 |
| E1-UI | 用正式控件登录、开广州、开车任务、点时间轴、真实浏览器视频帧、390 px 截图、停止 | 所有图层/浏览器/布局；无 CORS 可读画布时标失败并检查代理 |
| M1-ROUTE | 方向、模式、仅参考与不造线 | 高德网络、限额、超时、邻区 59/60 秒真浏览器 |
| R1 | 失败时尝试清理测试任务，记录 STOPPED/DONE | 服务端实际媒体资源计数、迁移/回滚、生产压测 |

`PARTIAL` 表示有未覆盖门槛，即使进程未报错，也不是 release 绿灯；`FAIL` 返回非零。媒体素材是运行产物，不提交 PNG/MP4，更不要提交真实媒体、签名、用户名或凭据。浏览器报错请只附脱敏场景 ID。失败时隔离实例应销毁或确认后台测试任务已经释放。不依赖 HTML V11 原型凭据，也不由本脚本发包或合并。
