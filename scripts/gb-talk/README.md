# 国标 28181 单通道语音喊话复跑

设备列表 → 实时点播 → 按住说话。此阶段是浏览器到设备扬声器的单向喊话，不是双工通话或多通道广播，也不涉及 ONVIF 回传。

## 边界

- 使用兼容的 Sip-Proxy 版本：通道寻址的 `gb28181.Invite.Talk`，INVITE 200 OK 事件带 `talkAnswerSdp`，BYE 事件返回 Call-ID。没有该接口的旧 SDK 会让按钮保持禁用，即使配置了通道；不能作为产品联调基线。
- 协商 GB28181-2022 UDP RTP/PCMA 8 kHz。只发送到已注册设备 IP；拒绝其他 IP、挂起或不支持 A-law 的 SDP。不支持 TCP 音频、媒体地址与 SIP 不同的 NAT、多节点共享发话、全双工、云端采音或自动开麦。
- 默认不启用：单实例、合适的 UDP 出口、HTTPS 前端，以及按站点逐个允许确认可喊话的设备/通道。设置 `voglander.gb-talk.channels=设备ID/通道ID[,设备ID/通道ID...]`、`voglander.gb-talk.media-ip`、必要时 `voglander.gb-talk.bind-ip`。授权需同时具备直播权限和既有的语音广播权限。
- 音频不会写入日志、数据库或文件。服务端每条通道仅允许一个短租约，回收时清空内存缓冲。页面失焦、松开、关闭或网络断开时停采音；服务端无新音频自动回收。操作日志只记操作者、设备和通道。

## Linux 隔离复跑

1. 在包含对应 Sip-Proxy 候选实现的本机 Maven 仓库构建 Voglander，构建对应 Vben 前端。不要将候选 JAR 当作 Maven Central 正式版本。
2. 先跑 `bash scripts/gb-talk/verify-rtp.sh`。使用两个 UDP socket 和 FFmpeg 独立解码验证 50 个 PCMA RTP 包。
3. 用隔离机器或隔离网络（固定回环端口，不能与在线实例混用）执行：

```bash
export VOG_JAR=/absolute/path/to/voglander.jar
export ZLM_BIN=/absolute/path/to/MediaServer
export REDIS_BIN=/absolute/path/to/redis-server
export VOG_FRONTEND_DIST=/absolute/path/to/vben/apps/web-antd/dist
export VOG_PLAYWRIGHT=/absolute/path/to/vben
export CHROME=/absolute/path/to/chromium
export GB_TALK_EVIDENCE=/absolute/path/to/evidence
bash scripts/gb-talk/run-local.sh
```

独立 Python 设备进行真实 SIP 注册、Catalog、Talk 200 OK、ACK 与 BYE；通过独立 UDP socket 解码浏览器合成麦克风的 G.711 样本。只输出包数、音量和频率，不保存收到的语音。浏览器以真实视频帧及设备实际收到的 1 kHz 测试音验收，另测抢占、松开/关窗和断线清理。真机扬声器、不同公网环境、ONVIF 和双工需单独验收。
