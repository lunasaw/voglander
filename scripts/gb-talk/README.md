# 国标 28181 单通道喊话和双向对讲复跑

设备列表 → 设备详情 → 实时点播，可选「按住说话」或「开始双向对讲」。双向模式在同一通话同时收发浏览器和设备的语音；不涉及多通道广播或 ONVIF 回传。

## 边界

- 使用兼容的 Sip-Proxy 版本：通道寻址的 `gb28181.Invite.Talk`，INVITE 200 OK 事件带 `talkAnswerSdp`，BYE 事件返回 Call-ID。没有该接口的旧 SDK 会让按钮保持禁用，即使配置了通道；不能作为产品联调基线。
- 协商 GB28181-2022 UDP RTP/PCMA 8 kHz。只发送到已注册设备 IP；拒绝其他 IP、挂起或不支持 A-law 的 SDP。不支持 TCP 音频、媒体地址与 SIP 不同的 NAT、多节点共享发话、云端录音或自动开麦。双向模式必须协商能同时收发的 SDP，拒绝接收方只听的应答。
- 默认不启用：单实例、合适的 UDP 出口、HTTPS 前端，以及按站点逐个允许确认可喊话的设备/通道。设置 `voglander.gb-talk.channels=设备ID/通道ID[,设备ID/通道ID...]`、`voglander.gb-talk.media-ip`、必要时 `voglander.gb-talk.bind-ip`。授权需同时具备直播权限和既有的语音广播权限。
- 音频不会写入日志、数据库或文件。服务端每条通道仅允许一个短租约，回收时清空内存缓冲。页面失焦、松开、关闭或网络断开时停采音；服务端无新音频自动回收。操作日志只记操作者、设备和通道。

## Linux 隔离复跑

1. 在包含对应 Sip-Proxy 候选实现的本机 Maven 仓库构建 Voglander，构建对应 Vben 前端。不要将候选 JAR 当作 Maven Central 正式版本。
2. 先跑 `bash scripts/gb-talk/verify-rtp.sh`。使用两个 UDP socket 和 FFmpeg 独立解码验证 50 个 PCMA RTP 包。
3. 在隔离环境执行以下命令。验收脚本使用当前平台的 `/api/v1/health` 探活，直接启动独立的 Redis、SQLite 和国标服务。浏览器阶段从本目录的 `zlm.ini.in` 生成临时媒体配置。脚本退出时清理运行目录，保留验收结果。

本地回环端口 `28781–28792` 依次用于平台、前端、ZLM 的 HTTP、RTMP、RTSP、WebRTC 和 RTP 代理、Redis、平台 SIP 服务端和客户端、模拟设备 SIP 和音频。ZLM 收流使用 `31700–31763`，平台对讲使用 `31764–31779`。这些端口须空闲。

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

独立 Python 设备进行真实 SIP 注册、Catalog、Talk 200 OK、ACK 与 BYE；通过独立 UDP socket 解码浏览器合成麦克风的 G.711 样本。只输出包数、音量和频率，不保存收到的语音。浏览器以真实视频帧及设备实际收到的 1 kHz 测试音验收，同时在同一 SIP 会话真实回传 700 Hz，浏览器的 Web Audio 输出链路实际检测到对应频率，设备同步解码 1 kHz。验证双向和单向各自结束、抢占、关窗与断线清理。真机扬声器、不同公网环境和 ONVIF 需单独验收。
