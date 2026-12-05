# ONVIF 与国标对照验收

基线：设备管理从空库启动，默认管理员从统一设备列表进入详情；ONVIF 和 GB28181 依协议各自管理。下表是证据矩阵，不是 ONVIF 认证。所有设备和素材均为隔离实验室合成数据。

| 操作 | 验收层级 | 结果与边界 |
| --- | --- | --- |
| 发现、待确认、登录、主辅码流 | Voglander 浏览器与独立摄像头进程 | 待确认不直接入库；经批准后实际 SOAP 验证。主流 HTTP-FLV 和 WebRTC 播放 640×360，辅流 HTTP-FLV 320×180，两路播放租约均释放。 |
| 设备在线与恢复 | Voglander 浏览器 + 单服务回归 | 浏览器读取实际设备信息并显示在线；独立测试覆盖鉴权失败不误判掉线、连续探测失败掉线和设备恢复。 |
| PTZ 与预置位 | Voglander 浏览器与设备实际状态 | 移动、停止、当前位置读回、预置位创建／查询／调用／删除。 |
| 设备告警事件 | Voglander 浏览器与设备实际通知 | PullPoint 订阅、收到设备发出的 IsMotion、续订、退订。此项不等同于全平台告警中心集成。 |
| 云端录像 | 独立真实 ZLM 与生产录像服务 | 开始录制后未完成文件不展示，停止后生成 271,356 字节 MP4。签名回放解码 65 帧；匿名请求被拒绝，合法 Range 返回 206。浏览器在统一归档时区后也实测录制、停止、查询并回放实际出画 640×360；长期分段、自动云录和远程归档未验证。 |
| 设备端录像 | 独立 ONVIF SDK 模拟器候选版 | 开始、停止、实存 MP4、UTC 时间窗查找、RTSP 回放解码 12 帧；排斥仅边缘相接的查询。实现是受限模拟录像任务，不是完整 Profile G；Voglander 正式制品与页面端到端另验。 |
| ONVIF 人形检测 | 真实 ONVIF SOAP → ZLM getSnap → YOLO11n | 两路独立合成码流分别命中／空场景不命中。两张原图均 640×640，命中分数 0.8517，边框 (149,33,302,580)，保存的命中 JPEG 与 ZLM 输出逐字节一致。进一步在实际浏览器中验证任务调度、事件入库和 640×640 原图显示，空场景没有生成命中。 |
| 录像定位与拖动 | 分协议验收 | 云端签名文件支持 HTTP Range。设备原生录像会话内精确 UTC 跳转、倍速、远程设备厂商兼容尚未验证，不能用 ZLM 平台录像替代。 |
| SIP 注册、广播和国标特有信令 | 不适用 | ONVIF 发现和主动探测不模拟 SIP 注册及注销；厂商专有配置、音频对讲、控制扩展按实际公布的设备能力验收。 |

### 复验索引

- [统一详情与实流浏览器截图及日志](https://github.com/lunasaw/voglander/actions/runs/47504376697/artifacts/15926560054)
- [平台 Java 17 回归](https://github.com/lunasaw/voglander/actions/runs/47505351393)；[云端录像、人形检测浏览器证据](https://github.com/lunasaw/voglander/actions/runs/47505980620/artifacts/15926708244)
- [独立 SDK 设备端录像候选](https://github.com/lunasaw/Onvif-Proxy/pull/2)；[SDK CI](https://github.com/lunasaw/Onvif-Proxy/actions/runs/47504496346)
- 模型为官方 YOLO11n，SHA256: `0ebbc80d4a7680d14987a577cd21342b65ecfd94632bd9a8da63ae6417644ee1`。阳性用 FFmpeg 循环播放一帧 Cesium Man © 2017 Cesium（CC BY 4.0；[Khronos glTF 样例](https://github.com/KhronosGroup/glTF-Sample-Assets/tree/main/Models/CesiumMan)，裁帧与缩放）；阴性用纯色生成图。把两路源分别配置为模拟器的主辅流，从 ONVIF GetStreamUri 获取真实 RTSP URL，调用同一个固定构建 ZLM `a962dde` 的 `getSnap`，把原图交给 `PersonFrameDetector.inspect`，断言一条 HIT、另一条 MISS，且仅 HIT 保留字节一致的 JPEG。只检测人形，不关联身份。

### 独立 ONVIF Lab 对齐

- 设备详情走纳管 ID；Lab 的控制验收只使用当前操作者启动的回环模拟 Server。两边共享 PTZ 和 PullPoint 服务。Lab 用读回的物理状态确认移动、停止和预置位生命周期，用收到的真实 SOAP 通知确认事件；不使用业务设备地址、不执行入库，不把 SOAP ACK 当通过。
- 设备录像在未发布的 SDK 候选和编译后的 Voglander 适配器之间也已实测：新 MP4 → 时间段查找 → ZLM 转发设备 RTSP → HTTP-FLV 解码 12 帧；他人不能关闭，所有者关闭后流返回 404。相关代码正等待新的 Maven Central 制品，未算正式详情或 Lab 浏览器闭环。
- 云端录像和人形检测需要真实媒体链路作为额外校验。Lab 独立预览共用设备详情播放器与同一媒体租约，已加主辅码流出画断言；Lab 的独立云录像和人形检测新增验证入口，配对浏览器验收与正式设备详情分别记录。Lab 录制进入独立归档命名空间，最多运行两分钟；人形结果短暂返回，不创建正式任务或写入证据库。
- Lab 云录像独立真实测试：ZLM `a962dde` 将主、辅 RTSP 录成新片段，经真实签名 HTTP Range 分别解码 57／69 帧；匿名和跨归档授权均拒绝。同一套测试中的正式云录像回归也解码了 57 帧。
