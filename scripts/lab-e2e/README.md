# GB28181 → ZLMediaKit → 浏览器 WebRTC 实验室

在隔离的本机上，用已有的 **Voglander Lab / 项目锁定的 Sip-Proxy** 模拟设备做真实 UDP SIP 注册和点播；不需要物理设备和私有视频。ZLM Starter 使用 Maven Central 正式版 1.0.12，不需要先编译或安装 Starter 源码。

## 启动

从 Voglander 仓库根目录执行：

```bash
docker compose -f scripts/lab-e2e/compose.yml up --build -d
docker compose -f scripts/lab-e2e/compose.yml logs -f voglander
```

等 Spring Boot 启动后访问 <http://127.0.0.1:18181/lab-e2e/index.html>。用**新建 Lab 数据库**的默认账号 `admin` / `admin123` 登录，点「开始验收」。演示结束点「停止 / 清理」或关闭整个 Lab：

```bash
docker compose -f scripts/lab-e2e/compose.yml down
```

只绑定本机的 18181（Voglander）/18082（ZLM HTTP/WHEP）/18000（ICE UDP、TCP）。三个容器共享隔离的网络命名空间，SIP 自环、Redis、RTMP 和 RTP 接收端不映射到主机。ZLM 镜像固定到 multi-arch digest，日志显示实际构建 commit。媒体接收端内部端口池保留 64 个端口，不映射到主机。默认账号、Loopback 通告和固定 Lab API secret 都不是生产配置。不要把 Lab 端口转发到公网。建议使用 Chrome/Chromium（启用 H.264 解码）。验收页会在空的 Lab 数据库中创建本机媒体节点，不会修改已有配置；发现其他已启用媒体节点时会拒绝运行。

## 数据流及验收标准

1. Lab 设备向本进程平台发 REGISTER，SIP 栈完成 Digest 后，真实 200 OK 回到设备；之后通过真实 SIP MESSAGE 上报 Catalog，验收页从数据库 API 确认通道可见。
2. 调用正常的 `/api/v1/live/start`：平台向真实 ZLM 开 RTP 接收口并发 SIP INVITE。Lab 收到 SDP，真实回 200 OK；验收页比较设备端 INVITE 和平台端应答的 Call-ID，而不是用 HTTP 200 替代 SIP 证据。
3. FFmpeg 生成的视频通过 RTMP 喂给同一台 ZLM 的源流 `live/lab_push`。ZLM 的 `startSendRtp` 把视频封成 RTP/PS 打到本次 INVITE 协商的目的端口；接收流是 `rtp/gb_live_...`，与源 RTMP 流不同。验收页只认可目标流的 RTP peer 和 `live.ready` Hook。RTP 时间是 API **观测到**的时间，不是抓包级首包时间；上游 API 在目标 RTP 源尚未形成时无法证明是否收到了无法解复用的原始 UDP 包。
4. 浏览器通过 ZLM WHEP 建立 WebRTC 会话。只有 `requestVideoFrameCallback` 给出非零尺寸和呈现计数，才报 `FIRST_FRAME`。收到 track、ICE connected、服务端 URL 存在都不算通过。

## 负向验收：信令成功但不发媒体

先停止正常栈，再启动另一份新会话（避免旧流被复用）：

```bash
docker compose -f scripts/lab-e2e/compose.yml down
LAB_AUTO_PUSH=false docker compose -f scripts/lab-e2e/compose.yml up -d
```

刷新验收页，重新点播。预期 REGISTER 和 INVITE 均有真实 200 OK；目标 RTP 流未被确认、无注册 Hook、无首帧，最终 `NO_RTP`。这个场景通过配置让模拟设备不发媒体，不修改生产点播策略。

| 结果 | 意义 |
|---|---|
| `PREFLIGHT_FAILED` | 登录、Lab 配置、SSE、设备注册或目录准备没完成 |
| `NO_SIP_ANSWER` | 点播未取得本次 Call-ID 的 INVITE 成功应答 |
| `RTP_PROBE_UNAVAILABLE` | SIP 成功，但 RTP 诊断接口在观察窗口内不可用，不能判断收流结果 |
| `NO_RTP` | SIP 成功，但在媒体观察窗口内未确认目标端收到可用 RTP |
| `NO_ZLM_STREAM` | 取得 RTP 证据，但未确认对应媒体流注册 |
| `NO_FRAME` | 流已注册，但浏览器尚未呈现视频帧 |
| `FIRST_FRAME` | 同一次点播的 SIP、RTP、ZLM Hook 和浏览器呈现均有证据 |

## 自动验收

[Starter 集成 CI](../../.github/workflows/zlm-starter-e2e.yml) 从 Maven Central 下载正式 JAR，
与容器内 Spring Boot 包嵌入的依赖逐字节比较，再在隔离的合成视频环境验证正常首帧及无 RTP 两种情况。
此检查不代替 ONVIF 真机、生产 TURN 或上游 API 全量测试。

自动化浏览器使用本机 loopback ICE；可通过 `LAB_SCREENSHOT=/绝对路径/frame.png` 保存通过时的画面。Node.js 22+，另需支持 H.264 的 Chrome/Chromium。默认进程沙箱保持开启；仅在已隔离的 CI 环境且无其他办法时，才可显式传 `CHROME_NO_SANDBOX=1`。

```bash
node --test scripts/lab-e2e/trace.test.mjs
CHROME=/path/to/chrome LAB_PASSWORD=admin123 node scripts/lab-e2e/browser-smoke.mjs FIRST_FRAME
# 重新以 LAB_AUTO_PUSH=false 启动之后：
CHROME=/path/to/chrome LAB_PASSWORD=admin123 node scripts/lab-e2e/browser-smoke.mjs NO_RTP
```

参考：[Voglander Lab](https://github.com/lunasaw/voglander#readme) · [Sip-Proxy](https://github.com/lunasaw/Sip-Proxy) · [ZLM WebRTC 用法](https://github.com/ZLMediaKit/ZLMediaKit/blob/master/webrtc/USAGE.md) · [ZLM Web API 源码](https://github.com/ZLMediaKit/ZLMediaKit/blob/a962dde/server/WebApi.cpp)
