---
name: voglander-e2e
description: 在另一台机器或 CI 上复现 Voglander 端到端验收；用于 ONVIF 设备和独立 Lab、GB28181 上下行信令、页面点播回放、RTSP/FLV/WebRTC 解码、ZLMediaKit 兼容与回归、验收报告或发布前门禁。
---

# Voglander 端到端验收

从仓库根目录调用脚本。只在**独立测试实例**使用随机凭证、临时数据库和合成视频，不把真实用户数据或设备引入默认流程。先指定本轮必须通过的功能、匹配的前后端 Git SHA、Sip-Proxy/Starter 依赖、媒体制品（镜像 digest 或二进制 SHA-256）及测试拓扑。没准备好依赖就标为阻塞，不要把只跑了构建或已有报告说成新机器验收。

**按协议选入口。** ONVIF 用 [ONVIF 复跑与验收](references/onvif.md)，不要用国标信令现象替代 SOAP、PullPoint 和设备原生录像。实验室结果不替代正式设备列表与详情；从空库登录 admin 验证“设备管理 → ONVIF 设备”，Lab 仍在“协议验证 → ONVIF Lab”。

1. **先跑可重复的基础链路。** [异机运行指南](references/runbook.md) 说明 Docker 和原生方式以及命令。没有设备用 FFmpeg 与项目模拟器；补订阅续期、退订、BYE 要用独立设备 JVM，不能拿同进程结果代替。
2. **拆开三类证据。** (a) HTTP 状态与业务码；(b) 同一会话的设备行为、SIP 标识、RTP 与媒体节点；(c) 浏览器实际解码及用户能看的内容。SIP 200、注册 API 200、SDP 成功、媒体 URL 和收到 track 都不是视频通过。
3. **正负用例成对做。** 例如成功出画 vs SIP 成功但没有 RTP，允许回放 vs 匿名/无效票据，代理操作后画面真正跳转 vs 节点只确认请求。真实源、协议模拟、HTTP 模拟、真实硬件分开记录。
4. **从用户入口复验。** 录制、回放、跨段/跨午夜、权限、UI 能力降级见[验收判据](references/gates.md)。遇问题依次排查实际构建产物、信令/媒体节点、传输代理、浏览器播放器，不同时调整多层来掩盖故障。
5. **交付脱敏证据。** 按 [报告模板](references/gates.md#报告模板) 逐项标明通过、失败、阻塞、不适用或未覆盖。截图和结果取自本轮真实跑出的证据，记录复跑命令和限制，不公开测试环境凭证、Authorization、原始生产报文或含秘密的 URL。

SIP 专项排查用同目录的 `debug-sip-comm`；跨服务异常归因用 `diagnose-error-logs`；后端驱动菜单/权限用 `add-menu-page`。本 skill 不替代部署、产品权限或真机认证。
