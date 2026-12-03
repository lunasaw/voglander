# GB28181 验收复验
环境：独立单站点原生进程、Voglander Lab / Sip-Proxy 1.8.7、FFmpeg、真实 ZLMediaKit、Chromium；无实体设备、未部署生产环境。

## 已验证
- 正式通道实时流自动录成 MP4；停止后按设备/通道和时间区间查到同一流的片段。浏览器实际出画，授权 Range 为 HTTP 206，未认证查询为 401，错误的播放凭证为 404。
- 媒体流管理页用相同国标流测试 HTTP-FLV 与 WebRTC，均实际解码 640 × 360；切换播放器释放前一播放对象，关闭弹窗释放 WebRTC。
- 同进程验收矩阵：32 项通过。用于点播的模拟设备实际收到零速 PTZ STOP；配置下载正确关联设备与 SN；模拟夹具覆盖配置、移动、设备录制控制、广播通知、告警和订阅记录。注销/重注册、INVITE/ACK、回放暂停/继续 INFO 均有 SIP 证据。INFO 通过不代表验了实体设备或帧级变速。

## 当前未通过或未覆盖
- 同进程：3 类同对话退订未通过。平台记录关闭意图和失败状态，不误报成功。同进程的 Sip-Proxy 1.8.7 在对话表中读取未确认对象；会话 API 及媒体释放和设备 SIP BYE 分开验收。
- 独立进程定向试验：平台发出同 Call-ID 的无正文 SUBSCRIBE（续订/退订），模拟设备 SDK 接收到但将空正文丢弃，因此仍不能标已续订或已退订。独立设备普通停播后约 44 秒，平台按原 Call-ID 发送 BYE，设备停止推流并返回 200。详见 [独立 JVM 复验](SIGNALING-INDEPENDENT.md)。
- 预置位设置/定位/删除没有正式 HTTP 功能；布撤防底层可用但没有同等可测试入口。保持显式未覆盖；不作真机、跨 NAT 或长时间稳定性保证。

## 重跑
- 后端：`python3 deploy/single-site/tests/signaling-acceptance.py --log /path/to/backend.log --output /path/to/signaling.json`，只在独立模拟单站点运行。非零退出状态区分失败和未覆盖。
- 前端：`node apps/web-antd/tests/gb28181-cloud-recording-smoke.mjs` 和 `node apps/web-antd/tests/media-preview-smoke.mjs`。先按单站点文档启动并 seed 模拟设备；两份测试只验证有自动录像的部署。

## 回放信令追加复验
加入回放跳转/倍速的类型化参数及录像会话校验。原生同进程矩阵升级为 34 项通过；同进程测试的模拟设备端确实解析了跳转到 10 秒的 MANSRTSP Range 和 2 倍速的 Scale。该结论仅指真实报文与参数到达模拟器，不宣称所有实体设备实现帧级跳转和倍速显示。

## 独立模拟设备订阅复验
模拟设备专用处理器只对已验证的同对话请求生效，确认双方标签、事件和 CSeq；没有替换平台 SDK 的全局处理器。独立双 JVM 中，目录、告警、位置均通过建立、同 Call-ID 续订 4 次和 Expires:0 退订，设备停止通知并返回 200。同进程回环的 SDK 对话限制仍按原结果记录；不拿两种拓扑互相冒充。
