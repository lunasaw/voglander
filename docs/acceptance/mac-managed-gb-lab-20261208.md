# 托管完整 GB28181 协议台：Mac 本机验收

本机验收已于 2026-12-08 执行。复用 Mac 的 127.0.0.1:18089 隔离验收实例，未新增宿主端口，验收期间现用 18080 的前后端容器、镜像均未改变。旧 18087 验收服务已停止，保留卷。

## 精确候选

- 协议台后端 `ee30aa88c67d1ecf183a8cd048a55ecd73b86247`；前端 #46 `b91ec6ff1f8f2cef6a17b1f2f901a84af7716f5f`。
- Mac 合成候选同时包含图像后端 #142 `0033b2acb8e5fdf6664a34b0f9236c6d9e9a05c0` 与前端 #47 `cdf31e61915fc085e5c6c8fd650c3bf792393d2b`；本报告只签协议台新增链路。
- 本机重建 Docker 镜像，使用临时 Maven Central 镜像/缓存；没有改变提交版本或复制任何凭据进 PR。基础无叠加 Compose 与同卷重启另见 [配对 CI](https://github.com/lunasaw/voglander/actions/runs/47983258038)。

## 通过项

1. **Mac Chrome 真实操作**：内置设备注册、目录上报、保活、平台目录、云台指令和双向真实 SIP 事件。播放器读取隔离 HTTP-FLV，HTML video 实际解码（有分辨率、可播放，播放时间推进），不是模拟响应。
2. **真实停播**：观测隔离 SIP BYE，播放器释放、受保护媒体入口随后返回 404；注销完成。
3. **真实命令与释放**：HTTP 检查观测 26 类真实 SIP/业务事件，FFmpeg 从独立隔离流解码 3 帧，检查重启、录像相关信令、预置位、布撤防、移动位置、只读配置、匿名拒绝、外部设备参数拒绝和禁用时释放媒体。
4. **隔离**：操作对象由后端固定到内置模拟设备和独立存储；保留同源授权，不把生产设备或事件流暴露给托管验证台。再次实测右栏画面和方向盘不靠恢复未隔离的老模式。

证据标记：`PASS isolated browser received and decoded actual FLV video`、`PASS browser controls, both SIP directions, actual BYE and media release`、`flv_decoded_frames=3`、`disabled_released_media=true`、`PASS_LOCAL_FULL_GB_PROTOCOL_AND_18080_UNCHANGED`。

范围：不开放外部目标、宿主文件路径或语音广播；标记录像等收到的真实回调，不把本验收扩张为所有录像介质与设备型号互通。真实高德路线与 device-simulator 的 20,000 台长稳不是本报告的通过项。Mac 本机切换属于验收之后的独立步骤。

## Mac 单实例切换复验

- 最终用户入口为 `http://127.0.0.1:18080/#/protocol-lab/gb28181`，运行同一已验收的前后端镜像。现用 SQLite 应用数据卷保持原挂载；应用数据快照已读验，原账号登录和切换前 3 条设备记录逐条复验通过。
- 媒体依赖重启后，原两台模拟相机和两个辅助服务已重新绑定并达到 healthy。最终 18080 Chrome 再验真实 FLV 出画、两侧 SIP 事件、云台、实际 BYE 和媒体释放，终态 `PASS_SINGLE_RUNNING_MAC_RELEASE_18080`。
- 验收端口 18087、18089 只停容器，数据卷均未删除；最终不再并行留两套接入入口。真实高德路线不属于本签收项。
