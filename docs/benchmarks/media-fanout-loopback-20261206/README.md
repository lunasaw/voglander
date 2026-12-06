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
