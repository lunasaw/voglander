# 媒体链路并发：Voglander 单节点

## 基线（未通过严格 FLV 过载门槛）

基于 `4e59c4874bbf0544addbfe22f7af92319f5f450b` 本地构建，ZLMediaKit `a962dde`（2 个 poller），独立 ONVIF Server 0.1.2、H.264 320×180 @15 FPS、4 个不同的合成机位、SQLite 和 Redis。解码端、模拟设备、Voglander 和 ZLM 共享同一台云机，流量均在 loopback。机器有其他并行验收负载；ZLM 在启动/运行中记录 6 次 `Stamp expired is abnormal`，所以这里的延迟是当次观测值，不是 SLA。

![基线并发与首帧延迟](baseline.svg)

| 场景 | 同时请求 | 同时出画 | 首帧 p95 | 结果 |
|---|---:|---:|---:|---|
| HTTP-FLV | 16 | 16 | 365.0 ms | 通过 |
| HTTP-FLV | 24 | 16 | 668.6 ms | 8 个响应没出画，未得到应有的 503 |
| HTTP-FLV | 32 | 16 | 684.3 ms | 8 个 ONVIF 预览 429、8 个未出画 |
| Chromium WebRTC | 16 | 16 | 726.5 ms | 通过 |
| Chromium WebRTC | 24 | 24 | 515.2 ms | 通过 |
| Chromium WebRTC | 32 | 24 | 928.6 ms | 8 个明确 HTTP 429 |

基线发现：FLV 控制器抛出的限流状态先被生产 Controller 异常日志切面拦截，包装为 HTTP 200，浏览器无法把它识别为限流。WebRTC 上表的 429 是独立 ONVIF 预览层在发起媒体代理前返回的，因此不受该缺陷影响。基线全部 7 档 FLV 控制 API 取样均有返回，所有预览代理均在结束后释放。

[FLV 原始观测](baseline-flv.json) · [WebRTC 原始观测](baseline-webrtc.json) · [复跑步骤](../../../scripts/media-bench/README.md)

不等同于两万设备信令测试，不代表同时支持 24 个摄像头、生产分辨率、跨网络/TURN 或长时稳态。

## 修复后验收（通过）

用产品提交 `928f08f08a6456f90b6d0deeb07cb016a35a3fed` 本机构建（可执行 JAR SHA-256 `3ceb0801c819ab62692150530a26fb86945f559ea8454ca49adb3e4419578ef0`）。
原始数据自 `2026-12-06T06:41:03.012486+00:00` 开始采集。停止同一云机上其他视频验收进程后复跑，
本轮 ZLM 异常时间戳警告 **0** 次，完整脚本退出 0。每个成功直播会话收到首帧后继续读取 6 秒。
这是共享宿主机上的短时验证，不代表生产 SLA。

![修复后并发与首帧延迟](verified.svg)

| 协议 | 并发尝试 | 实际同时出画 | 首帧 p95 | 明确限流 |
|---|---:|---:|---:|---|
| HTTP-FLV | 4 | 4 | 325.0 ms | 无 |
| HTTP-FLV | 8 | 8 | 270.4 ms | 无 |
| HTTP-FLV | 16 | 16 | 571.5 ms | 无 |
| HTTP-FLV | 24 | 16 | 370.4 ms | HTTP 503 × 8 |
| HTTP-FLV | 32 | 16 | 547.9 ms | HTTP 503 × 8，接入 HTTP 429 × 8 |
| HTTP-FLV + 混合负载 | 16 | 16 | 378.6 ms | 无 |
| Chromium WebRTC | 4 | 4 | 172.6 ms | 无 |
| Chromium WebRTC | 16 | 16 | 293.4 ms | 无 |
| Chromium WebRTC | 24 | 24 | 486.4 ms | 无 |
| Chromium WebRTC | 32 | 24 | 497.3 ms | HTTP 429 × 8 |

- **混合场景**：16 路直播都实际同时解码。在这段窗口中启动云录制（开始携带实际媒体流，API 77.5 ms），同时请求带签名的旧档案（解码 30 帧）；录制停止后列出新片段并解码 30 帧。独立 GB28181 对讲模拟器确认设备收到 1000 Hz，平台端收到 700 Hz，设备共收到 40 个 RTP 包，正常 SIP BYE。这验证每项一条业务在直播负载下可用，不代表录像、回放或对讲的独立并发上限。
- **控制与资源**：FLV 六档采样的 159 次鉴权设备接口探针全部成功，最高一档 p95 17.8 ms。各档结束都确认 ZLM 预览代理清空，关流后的检查用时最多 2.3 ms。采样峰值 RSS：Voglander 872.3 MiB、ZLM 31.3 MiB、Redis 4.7 MiB；FD 峰值分别 146、108、8。不将短时 RSS 当作内存泄漏结论。
- **状态回归**：只对媒体预览端点绕过旧切面，防止日志序列化鉴权参数、也让原生 HTTP 状态保留。真实 MVC 切面回归修复前重现 401 和 503 被包装成 HTTP 200，修复后 3/3 通过。实机进程复跑时，24 个 FLV 请求明确拒绝 8 个（503），32 个请求明确拒绝 16 个（8 个 ONVIF 接入 429、8 个 FLV 503），且随后仍能恢复接纳 16 个。
- **未通过的尝试保留**：本修复版本的一次共享宿主机复跑出现 ZLM 异常时间戳警告（8 次）和控制请求超过 13 秒，早期档位掉帧/不出画。该轮未计入容量通过。详见[拒收轮摘要](host-stall-rejected.json)。

[修复后 FLV 原始数据](verified-flv.json) · [修复后 WebRTC 原始数据](verified-webrtc.json) · [精确产品提交 CI](https://github.com/lunasaw/voglander/actions/runs/47618823502)
