# Synthetic vision task acceptance

Target: isolated single-site deployment, explicitly enabled with the vision-task compose overlay. Use only generated fixtures and enrolled synthetic roles. Device management provides registration and historical position facts; the task page is the only trigger in this flow.

## What the acceptance exercises

- Five separate SIP UAs register, return Catalog items, and notify MobilePosition. Five corresponding independent FFmpeg streams are confirmed on ZLMediaKit. This task fixture uses local RTMP for the generated pixels; it does not replace the separate GB28181/RTP transport acceptance.
- A single online task scans all five fixture channels. Its idempotency key replays the same task identity without starting another scan. Each channel has its own verdict; only hits reach the persisted event map.
- A continuous task emits persisted rounds. The browser checks a real 640×360 WebRTC frame from the hit channel, disappearance after confirmed misses, then a new hit. Stop verifies no further events and a different task cannot read the batch.
- An archive search decodes the original clips. Five channel events retain the source timestamp, historical coordinates, original clip and seek position. The browser checks original-video replay from timeline clicks after database re-open.
- A separate YOLO person task can be restricted to one registered fixture channel and does not need a face template. Optional priority resampling refreshes a hit channel once within a continuous round; it does not create a separate recurring task or block cancellation.
- With a configured AMap JS key and same-origin proxy, the browser checks that the real walking API supplies geometry and that the page renders a segment. It never replaces a failed walking request with a straight line. The path is a route suggestion, not measured movement.

## Repeatable checks

1. Start the isolated stack with all required single-site overlays, a new SQLite database, the five fixture bindings, existing face assets, and the trusted local YOLO model.
2. Run `python3 deploy/single-site/tests/vision-tasks-e2e.py` with the initial test admin and SIP passwords set in the test environment (not checked into Git). The test is restricted to loopback.
3. Serve the matching frontend build and run `apps/web-antd/tests/vision-tasks-live-smoke.mjs` by passing its absolute path as `VOG_LIVE_SMOKE_PATH` before step 2. Run `apps/web-antd/tests/vision-tasks-smoke.mjs` after step 2. Set `VOG_EXPECT_MAP=1` to require real high-quality provider responses and at least one rendered route segment.
4. Record each scenario separately; screenshots show only synthetic camera data. No result here implies camera-vendor interoperability, a production deployment, or coverage of arbitrary person identification.

### 长任务、机位断线和应用重启

用独立回环实验站点。先跑原五机位 fixture 验收生成设备/通道等状态，再复制该站点的 SQLite、平台媒体目录和插件索引。将复制后的平台目录命名为 `vision-recovery-lab-*`。不要对共享或正式服务运行长测。

1. 使用包含正常 GB28181 注销回执修复的 Sip-Proxy 构建候选包，启动该隔离站点的 Redis、ZLMediaKit 和合成演练插件，暂不启动 Java。
2. 准备原单站点测试相同的回环配置（包括插件令牌、合成机位绑定及独立媒体存储），并设置 `VOG_TEST_SIP_PASSWORD` 和 `VOG_ADMIN_PASSWORD`。
3. `VOG_SOAK_SECONDS=1800 bash deploy/single-site/tests/run-vision-task-recovery.sh`。运行器只重启它创建的 Java 子进程。
4. 检查 JSON 行的 `gb-offline-reconnect`、`backend-restart`、`media-recovered`、`complete`。正式通过要求设备注销回执 200，断线仍有另外四台、重连恢复五台，重启前已落库事件仍在、相同的事件原片哈希一致、重启后任务继续，最终无重复事件 ID。
5. 这个试验重复发布 93 秒合成媒体批次，批次间间断也是测试的一部分，不等同于 30 分钟无间断媒体容量。另用独立设备模拟器跑并发媒体并实际解码。

### 时间轴分页回归

用已验收的五机位归档的**干净副本**。复制 SQLite、证据文件与插件状态，数据库文件放在 `timeline-lab-*/data/app.db`。运行 `python3 deploy/single-site/tests/seed-vision-timeline-history.py timeline-lab-*/data/app.db`，取得任务 ID。使用同一份隔离数据启动前后端，设 `VOG_TIMELINE_TASK` 为该 ID，在前端运行 `node apps/web-antd/tests/vision-timeline-history-smoke.mjs`。这 205 个记录验证分页契约；复制记录保留原始合成录像，不代表额外做了 200 次检测。
