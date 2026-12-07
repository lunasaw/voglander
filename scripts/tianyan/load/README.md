# 天眼 V11 合成负载入口

仅针对启动在显式 http://127.0.0.1:<端口> 的独立实验环境。使用广州内置 A/B/C/D 合成目录，分别建立一个车辆演练和一个人员演练。绝不使用真实车牌、人员、摄像机、第三方地图、生产数据库或公网地址，不伪造 50 台事件源。

## 启动条件

- Node 20+；Java 17 对应 Voglander 构建。应用和 Redis 独立回环端口，使用新实验库，任务引擎启用。持续负载要关掉七帧即停的固定 UTC 录像夹具：--voglander.tianyan.fixed-fixture-enabled=false。单独的配对验收仍使用固定夹具。
- 两个不同的实验账号预先完成授权；用它们的短期 token 配置 TY_LOAD_OWNER_TOKEN 和 TY_LOAD_SECOND_TOKEN（可省略第二个；报告会记为单主体，不算跨账户负载）。脚本不创建账号，不保存 token 或游标。
- 给 TY_LOAD_PID 传启动该回环服务的 Java PID。默认只记录采样；要给出进程内存上限门槛，加 TY_LOAD_MAX_RSS_MIB。脚本只读取指定 PID 的 Linux /proc RSS、线程及 FD，绝不扫描其它进程。建议使用全新实验库，避免混入同账户已有任务。
- 仔细记录实际构建 SHA 和 jar SHA256，且检查启动的是该包；脚本没有权限替你验真假构建。可用 TY_LOAD_DB 明确数据库为 SQLite、MySQL 或 PostgreSQL。

```sh
node scripts/tianyan/load/run.mjs --self-test
export TY_LOAD_BASE=http://127.0.0.1:24287
export TY_LOAD_BACKEND_SHA=ACTUAL_GIT_SHA
export TY_LOAD_JAR_SHA256=ACTUAL_JAR_SHA256
export TY_LOAD_DB=SQLite
export TY_LOAD_PID=actual_pid_here
export TY_LOAD_MAX_RSS_MIB=900
export TY_LOAD_REPORT=/tmp/tianyan-load-smoke.json
# 安全地另设短期 TY_LOAD_OWNER_TOKEN/TY_LOAD_SECOND_TOKEN，再执行：
node scripts/tianyan/load/run.mjs --smoke --workspace
# 30 分钟：
TY_LOAD_REPORT=/tmp/tianyan-load-30m.json node scripts/tianyan/load/run.mjs --workspace
```

加 --workspace 复现浏览器的双流：10 个观察者各带 1 条工作台订阅和 1 条任务订阅，共 20 条 SSE；只跑任务流时省略此选项。无选项默认 1800 秒、2 秒查询间隔、主动断线每观察者 120 秒一次，首波依观察者按 2.4 秒错开。快测为 40 秒、同样的短查询间隔、每观察者只主动断一次。变量 TY_LOAD_SECONDS、TY_LOAD_QUERY_MS、TY_LOAD_STAGGER_MS、TY_LOAD_RECONNECT_SECONDS 可调，但有上／下限。专门测试突然的多浏览器故障重连可将 TY_LOAD_STAGGER_MS=150 并另存报告，不得与默认错开轮换混写。

## 判定

- 5＋5 个观察者使用任务级 SSE，各自每轮查区域和事件接口，不能看见其它任务或非合成机位。每个观察者保持独立 UUID 作为 X-Tianyan-Consumer，断线时使用上个游标重新连接，至少各续接一次并交付随后观测。每个观察者与数据库归档按稳定 ID 对账（剔除开头和尾段各 4 秒），检查无漏、重复游标或无效 reset。HTTP 503 会退避重试以便持续取证，但仍明确标 FAIL；远端关闭及重连次数分别归档。
- Geo API 按接口分别报告 p95；实时投递延迟以观测 receivedAt 至 HTTP 客户端收到对应 observation.upsert 的时间差计，排除连接 ready 前的历史追回。草案上限分别为 500 ms 和 2 s。
- 结束并行停任务，等待服务 STOPPED/DONE，再复查无新增观测。记录停止后早期样本，显式销毁自己的短请求池和 SSE Agent 后再等待默认 40 秒静置；晚采样后使用一次性连接复核归档，可用 TY_LOAD_QUIESCE_SECONDS 设置。报告 RSS、线程、FD 与 socket 的变化；RSS 不回到初始值不等于内存泄漏，需结合 30 分钟走势；连接池／线程有残余允许值，业务媒体服务器／任务资源仍需独立账本确认。缺 RSS 约束记 PARTIAL_NO_PROCESS_BOUND，超阈值或其它断言失败以非零退出。
- 这些观察者是 HTTP/SSE 模拟客户端，不是 10 个实际 Chromium；只验证 A/B/C 实际采样及同一合成演练目录的配置范围，不能代替 50 机位规模、生产线路、真机、地图或 DB 全矩阵。真实录像解码、源资源释放、重启和权限仍有各自的门槛。

## Optional 50-source synthetic workspace fixture

The default tracking/sample profile is unchanged. Enable the event-only publisher in a fresh isolated server using its opt-in configuration (see docs/acceptance/tianyan/load-fixture.md on the backend candidate): owner actor 1, another enrolled actor 2, run LOAD-030, 360 rounds, 5000 ms fixed delay, 25000 ms initial delay. No target matching, video or evidence is added by this fixture; the two tracking tasks keep A/B/C/D as their maximum source catalog.

```sh
TY_LOAD_SECONDS=1900 TY_LOAD_STAGGER_MS=150 \
TY_LOAD_FIXTURE_RUN=LOAD-030 TY_LOAD_FIXTURE_ROUNDS=360 \
TY_LOAD_REPORT=/tmp/tianyan-load50-360.json \
node scripts/tianyan/load/run.mjs --workspace --event-fixture
```

Both distinct lab tokens are mandatory. The publisher's workspace observers must each see the exact contiguous sequence from round 1/A through the final round/LOAD-050. The encrypted cursor is opaque; the audit compares application order, uniqueness, paged archived event IDs, exact item/camera counts and absence of media. The other actor's workspace and archived snapshots must contain no fixture; neither task stream may receive any fixture event. Event-only latency is reported separately from tracking observation latency.

For a reduced smoke, use --smoke, TY_LOAD_OBSERVERS_PER_TASK=1, and a matching two-round server configuration (for example 1 s fixed delay, 10 s initial delay, 22 s test window). Capacity mode always uses five observers per task. The 1900 s window allows for 360 five-second delays plus startup and writes; do not claim 360 rounds complete unless the exact 18,000-event audit passes. Run sustained cases serially and use a new actor lab database/run label each time.
