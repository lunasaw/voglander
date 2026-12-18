# Voglander 端到端验收

按[后端独立验收](../../../../docs/development/workflow.md#后端独立验收)先选本轮场景。普通 API 用 Apifox 或自动化脚本请求隔离候选，核对成功、拒绝、异常和状态回读。没有设备或媒体依赖时直接跳过公共环境。只有用户明确要求前端或联调才跑页面、截图或浏览器回归。

## 公共环境

Mac 上的开发自验与独立 QA 默认复用 Docker Compose 项目 **`vog-shared`**。配置、脚本和凭据留在 Voglander 工作区的 `.vog-ci/shared-media/`，不在业务仓库内。用主仓定位目录，关联 worktree 也适用。

```bash
repo="$(dirname "$(git rev-parse --path-format=absolute --git-common-dir)")"
lab="$(dirname "$repo")/.vog-ci/shared-media"
# 确认是本机 Voglander 工作区，先看 README.md 和服务状态
(cd "$lab" && cat README.md && docker compose ps)
```

- 按需检查用到的端口、源或协议。全栈排障可在该目录用 `python3 -B check.py status`，会登录并主动探测 ONVIF，不点播。单协议检查独立执行。下文的 `check.py` 命令均在该目录执行，固定访问公共后端，不能拿它的报告给另一个候选签收。
- 公共后端 `http://127.0.0.1:28181`，健康路径 `/api/v1/health`。ZLM 节点 `zlm-product`，管理 API `http://127.0.0.1:18082/index/api/`，RTSP/TCP `18554`，RTMP `11935`。仅限本机回环。勿切换整站 `18080` 或 dev API `18181`。密钥由本机工具读取，不输出或提交 `private/`。
- 仅使用合成数据和隔离凭据，不接入真实用户或现场设备。日常复用常驻服务，不重建、重启或清卷。只清本轮创建的流、会话和代理，保留公共设备及 `live/onvif-main`、`live/onvif-sub`。维护恢复时确认无人占用，按本机手册用 `./up.sh`。
- 公共目录不存在、网络不通、通道占用或能力不匹配时，按[隔离运行指南](runbook.md)复用同版镜像和合成素材另起本轮所需组件。无法满足的依赖只阻塞相关场景，不触碰现役环境。

## 按场景选用

| 验收对象 | 复用方式与证据 |
|---|---|
| 拉流、代理、转封装 | 可并发读取 `rtsp://127.0.0.1:18554/live/onvif-main`（640×360）或 `onvif-sub`（320×180）。Docker Desktop 客户端可将主机换成 `host.docker.internal`。公共流只作输入，代理使用候选自己的 ZLM、独立流名和存储。FFmpeg 分别限时解码上游和输出，明确选择视频轨，记录帧数、尺寸、时间或摘要、退出码和错误，停流后回读。 |
| 国标注册、目录、点播 | [外置 device-simulator](../../../../deploy/single-site/README.md#外置-gb28181-模拟设备单台隔离联调) 使用独立 JVM，只支持一个回环 SIP 上级、一个通道，PS/RTP UDP 合成直播每次最长 20 秒。公共设备 `34020000001320000190`，通道 `34020000001310000190`。串行使用，先查占用，勿停止别人的会话。公共链路自检用 `python3 -B check.py gb`。 |
| ONVIF 设备与预览 | 公共设备 `Shared ONVIF`，SOAP 端点 `127.0.0.1:38091` 仅栈内回环可达。按需查正式设备列表、探测与回读 presence、信息、主辅 URI、建停预览和代理回收。公共自检 `python3 -B check.py onvif` 还会解码 RTMP、HTTP-FLV。其他能力按 [ONVIF 专项](onvif.md) 选测。 |
| 录像、订阅、WebRTC、真机 | 国标录像回放选[内置模拟器](../../../../deploy/single-site/compose.simulator.yml)，订阅续期、退订和 BYE 用支持该行为的独立设备 JVM。设备录像与云录像分别验。WebRTC 首帧用实际协议客户端或后端实验台。厂商特性、跨网兼容、容量另行安排，公共栈不做压测。 |

**隔离候选。** 只读公共视频源时直接让候选拉流。公共模拟器、ZLM 的 Hook 和 SIP 上级已绑定公共后端。另一个候选要接收注册或回调、调用栈内 SOAP、写入设备状态或注入故障时，按需另起独立 Compose 项目，复用同版依赖，隔离端口、库卷、Redis、凭据和运行目录。国标按[运行指南](runbook.md)叠加[外置模拟器配置](../../../../deploy/single-site/compose.external-simulator.yml)，检查单节点回调、在线状态和心跳推进。不要改公共 Hook 或替换公共 JAR。

## 国标停流和快速重开

先按设备核注册鉴权、心跳和目录。点播时按会话关联 INVITE/ACK、Call-ID 摘要、RTP、ZLM Hook、视频解码和停止/BYE。最后一个引用释放后会延迟回收。按目标流轮询 `/api/v1/live/list`、ZLM `listRtpServer` 和 `getMediaList`，确认会话、监听、流都已消失。

[后端 #418](https://github.com/lunasaw/voglander/issues/418) 跟踪同节点、同应用、同通道回收后立即重开只出一帧。独占通道时可用 `python3 -B check.py gb --twice` 检查公共基线。在修复候选上用相同时序独立复验，回收后不加等待，确认两个不同的 Call-ID、两次各至少 10 帧及最终回收。FFmpeg 退出 0 仍须核帧数。`--gap 2` 仅作延时对照，不能覆盖立即重开的失败。

## 交付与专项复跑

按[验收判据和报告模板](gates.md)记录候选完整 SHA、实际制品摘要、涉及的 Sip-Proxy/Starter 与 ZLM 版本、复用及隔离范围、命令、实跑项、未测项和清理结果。保留原始失败和相关正反例，分开记录协议模拟、真实硬件、HTTP 断言与解码证据。鉴权、报文和媒体地址脱敏。

涉及前端时另记匹配的前端 SHA，从正式入口观察用户可见结果。仓库根目录的 `.agents/skills/voglander-development/scripts/product-smoke.sh` 默认连跑三组，按[运行指南](runbook.md)选用，不能给后端小修追加跨端回归。验收不授予部署权限，也不替代真机认证。
