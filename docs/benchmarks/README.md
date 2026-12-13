# 压测与恢复报告

[文档总览](../README.md) · [功能验收](../acceptance/README.md) · [区域媒体编排](../architecture/regional-media-workbench.md)

下列报告记录 2026-12-06 的测试。信令容量统计设备注册、目录和心跳，媒体并发统计实际出画的播放会话。比较结果时请核对数据库、负载时长和测试拓扑。

## 信令与媒体容量

| 关注点 | 报告 | 如何解读 |
| --- | --- | --- |
| SQLite 短轮 | [2 万台信令基线](gb28181-20000-20261206/README.md) | 同时在线和目录齐全时，仍需检查心跳时效和指令回包。保留了未通过项。 |
| PostgreSQL 长轮 | [2 万台信令对照](gb28181-pg12-20k-20261206/README.md) | 分开查阅[首轮结果](gb28181-pg12-20k-20261206/release-gate.json)和[正式复测](gb28181-pg12-20k-20261206/verified-gates.json)。结论限于信令。 |
| HTTP-FLV 与 WebRTC | [单节点回环并发](media-fanout-loopback-20261206/README.md) | 对照基线、修复后出画与限流结果，另存有[宿主机停顿的拒收轮](media-fanout-loopback-20261206/host-stall-rejected.json)。 |

## 播放、级联与故障恢复

| 场景 | 报告 | 配套数据 |
| --- | --- | --- |
| 断流和 ZLM 重启 | [国标播放恢复与录像缺口](gb28181-recovery-20261206/README.md) | [结果摘要](gb28181-recovery-20261206/summary.json) |
| 两级平台 | [级联恢复与设备录像定位](cascade-resilience-20261206/README.md) | [直播事件](cascade-resilience-20261206/live.jsonl) · [录像事件](cascade-resilience-20261206/archive.jsonl) |
| 录像控制与手动预览 | [组合候选阶段报告](cascade-replay-20261206/README.md) | [原生控制](cascade-replay-20261206/native-control.jsonl) · [ONVIF 控制](cascade-replay-20261206/onvif-control.jsonl) · [预览租约](cascade-replay-20261206/manual-preview-leases.jsonl) |
| 区域媒体 | [调度](regional-media-20261206/README.md) · [节点故障与恢复](regional-media-20261206/node-health.md) | [调度事件](regional-media-20261206/result.jsonl) · [节点事件](regional-media-20261206/node-health.jsonl) |

核对组合候选时，还可查看 [JAR 摘要](cascade-replay-20261206/candidate-jar.sha256)、[定向测试记录](cascade-replay-20261206/focused-tests.txt)和[隔离租约夹具补丁](cascade-replay-20261206/isolated-lease-fixture.patch)。

## 天眼 V11 合成演练

- 先对照[交付目标](../architecture/tianyan-v11-release-goal.md)和[验收矩阵模板](tianyan-v11/acceptance-matrix.md)，再查看[实现检查点](tianyan-v11/implementation-checkpoint-20261206.md)。
- [配对合成演练](tianyan-v11/paired-synthetic-20261206.md)与[区划接入检查点](tianyan-v11/region-catalog-checkpoint-20261206.md)分别列出当时的候选和未覆盖项。
- [负载报告](tianyan-v11/load-acceptance.md)附[合成负载数据](tianyan-v11/load-fast-b67-20261206.json)。结论仅适用于记录的负载与重连方式。
