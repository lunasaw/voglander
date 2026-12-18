# GB28181 级联

[专题架构](../architecture/README.md) · [区域媒体编排](../architecture/regional-media-workbench.md) · [双平台演练](../../scripts/cascade-e2e/README.md)

本平台作为下级向上级注册，并把选定的本地通道映射为上级可见的通道。排查时先确认上级平台、映射通道、本地设备和本地通道的对应关系。请按配置查找映射，避免从编号前缀推断归属。

## 按链路定位

| 场景 | 核对方式 | 源码入口 |
| --- | --- | --- |
| 注册与保活 | 分别核对注册续期和在线心跳。平台的注册状态与视频是否已出画分开判断。 | [注册调度器](../../voglander-integration/src/main/java/io/github/lunasaw/voglander/intergration/wrapper/gb28181/cascade/CascadeClientScheduler.java) |
| 目录与订阅 | 目录查询返回向该上级开放的通道。目录、告警和位置的后续通知还取决于订阅状态。 | [查询](../../voglander-integration/src/main/java/io/github/lunasaw/voglander/intergration/wrapper/gb28181/cascade/CascadeQueryHandler.java) · [订阅](../../voglander-integration/src/main/java/io/github/lunasaw/voglander/intergration/wrapper/gb28181/cascade/CascadeSubscribeHandler.java) |
| 直播与回放 | 核对映射、INVITE 对话、下游流和上行 RTP 转发。停止时按 Call-ID 核对会话释放，同一通道可以有多个会话。 | [媒体会话](../../voglander-integration/src/main/java/io/github/lunasaw/voglander/intergration/wrapper/gb28181/cascade/CascadeMediaInviteListener.java) · [RTP 转发](../../voglander-integration/src/main/java/io/github/lunasaw/voglander/intergration/wrapper/gb28181/cascade/CascadeRtpRelay.java) |
| 设备录像查询 | 从本地设备和查询时间窗找回上级请求，再核对返回给上级的通道与请求序号。 | [录像查询与聚合](../../voglander-integration/src/main/java/io/github/lunasaw/voglander/intergration/wrapper/gb28181/cascade/CascadeRecordService.java) |

[恢复与录像定位](../benchmarks/cascade-resilience-20261206/README.md)及[录像控制与预览租约](../benchmarks/cascade-replay-20261206/README.md)分别记录当时实测的行为和限制。

## 受管准入方案

[受管级联配置和回收规则](managed-attempt-proof.md)说明显式配对、节点监管、一次性票据与双端终态。[双站验收](../../scripts/cascade-e2e/managed/README.md)提供隔离验证入口。

[早期可信代次缺口](trusted-generation-gap.md)及[实现分析](trusted-generation-gap-analysis.md)记录引入监管器前的设计约束。
