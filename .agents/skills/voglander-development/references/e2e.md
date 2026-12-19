# Voglander 端到端验收

**仅用户明确要求真实验收时，才使用本手册中指定的部分。** 日常按[后端独立验收](../../../../docs/development/workflow.md#后端独立验收)用 Mock 数据在进程内测试接口，设备和媒体依赖也用 Mock。全量另需明确要求，全量契约测试不进入本手册。只验某个接口就只请求该接口及必要回读，不附加公共设备、实帧或页面。前端、联调和部署分别核对授权。

## 公共环境

仅当用户指定的真实验收需要设备或媒体时，开发与独立 QA 才在 Mac 复用 Docker Compose 项目 **`vog-shared`**。公共后端入口是 `http://127.0.0.1:28181`，健康路径为 `/api/v1/health`。ZLM 节点 `zlm-product` 提供管理 API `http://127.0.0.1:18082/index/api/`、RTSP/TCP `18554` 和 RTMP `11935`。仅开放本机回环。整站 `18080` 和 dev API `18181` 保持原状。

**先核对实际版本。** 公共环境固定镜像，不自动跟随 `dev`。2026-12-18 的实测组合为后端 [dev 94139f80](https://github.com/lunasaw/voglander/commit/94139f8052b7c5af1e04072eeaa185e3053bd55f)、[device-simulator 771a18f](https://github.com/lunasaw/device-simulator/commit/771a18f724f90403186984019ae6fd2735aa6fe1) 和 ZLM `a962dde`。[18090 模拟器控制台](http://127.0.0.1:18090/) 在独立的 Compose 项目中运行，使用自带的演示上级。公共设备的注册和点播结果以 `28181` 和公共 ZLM 的回读为准。

从本机主仓或关联 worktree 定位工作区的 `.vog-ci/shared-media/`。以下只读命令检查运行中的后端和国标模拟器，按需选用。用 `backend` 服务核对后端，`onvif` 容器可沿用旧镜像中的独立设备 JAR。

```bash
repo="$(dirname "$(git rev-parse --path-format=absolute --git-common-dir)")"
lab="$(dirname "$repo")/.vog-ci/shared-media"
(
  set -euo pipefail
  cd "$lab"
  cat README.md
  docker compose ps
  backend="$(docker compose ps -q backend)"
  fmt='{{.Name}} {{.Image}} {{index .Config.Labels "org.opencontainers.image.revision"}}'
  docker inspect --format "$fmt" "$backend"
  docker cp "${backend}:/opt/voglander/voglander.jar" - | tar -xOf - | shasum -a 256
  # 仅国标场景
  docker inspect --format "$fmt" "$(docker compose ps -q simulator)"
)
```

- 将运行镜像 ID、完整 revision 和 JAR SHA-256 与本轮候选及部署记录对账。本次部署将 SQLite 从 1.0.35 升至 1.0.37，后端 JAR 摘要为 `4e6f0fae0e58271018a93ac4ff7f99334a45363d482181c42755ac5f758609cd`，本机部署与回滚记录在 `$lab/reports/backend-94139f8052b7/report.md`。版本无法对应时，公共结果只用于环境排障。
- 下文的 `check.py` 均在 `$lab` 中执行，固定访问公共后端。按协议选自检。全栈排障可用 `python3 -B check.py status`，会登录并主动探测 ONVIF，不点播。密钥由本机工具读取，勿输出或提交 `private/`。
- 只用合成数据和隔离凭据。只清本轮创建的流、会话及代理，保留公共设备和常驻主辅流。本轮真实验收不重启、不重建、不清卷。获准维护或升级时，先确认无人占用，按本机手册保护数据和回滚入口。涉及 SQLite 迁移时先在副本上演练，停写备份，保留与旧程序匹配的旧库。切换后回读运行版本、设备重新注册、目录和心跳。
- 公共目录不存在、网络不通、通道占用或能力不匹配时，按[隔离运行指南](runbook.md)复用同版镜像和合成素材另起本轮所需组件。无法满足的依赖只阻塞相关场景。

## 按场景选用

仅取用户明确要求真实验收的行及步骤。若脚本还会运行未授权场景，改用范围匹配的入口。

| 验收对象 | 复用方式与证据 |
|---|---|
| 拉流、代理、转封装 | 可并发读取 `rtsp://127.0.0.1:18554/live/onvif-main`（640×360）或 `onvif-sub`（320×180）。Docker Desktop 客户端可将主机换成 `host.docker.internal`。公共流只作输入，代理使用候选自己的 ZLM、独立流名和存储。FFmpeg 分别限时解码上游和输出，明确选择视频轨，记录帧数、尺寸、时间或摘要、退出码和错误，停流后回读。 |
| 国标注册、目录、点播 | 公共设备 `34020000001320000190`，通道 `34020000001310000190`。独立 JVM、单个回环 SIP 上级，按需发送 PS/RTP UDP。公共版 `771a18f` 的 160×90 H.264 合成源每 20 秒循环，须主动停止。串行使用，先核空闲，勿停止他人会话。单次自检用 `python3 -B check.py gb`，重开见[下节](#国标停流和快速重开)。 |
| ONVIF 设备与预览 | 公共设备 `Shared ONVIF`，SOAP 端点 `127.0.0.1:38091` 仅栈内回环可达。按需查正式设备列表、探测与回读 presence、信息、主辅 URI、建停预览和代理回收。公共自检 `python3 -B check.py onvif` 还会解码 RTMP、HTTP-FLV。其他能力按 [ONVIF 专项](onvif.md) 选测。 |
| 录像、订阅、WebRTC、真机 | 国标录像回放选[内置模拟器](../../../../deploy/single-site/compose.simulator.yml)，订阅续期、退订和 BYE 用支持该行为的独立设备 JVM。设备录像与云录像分别验。WebRTC 首帧用实际协议客户端或后端实验台。厂商特性、跨网兼容、容量另行安排，公共栈不做压测。 |

**隔离候选。** 只读公共视频源时可直接拉流。公共模拟器的 SIP 上级与 ZLM Hook 已绑定公共后端。并行 PR、其他候选接收注册或回调、调用栈内 SOAP、写入业务数据、注入故障时，按[运行指南](runbook.md)另起独立 Compose 项目，隔离端口、库卷、Redis、凭据和运行目录。不要改公共 Hook 或替换公共 JAR。

**复用版本。** `94139f80` 的[外置模拟器配置](../../../../deploy/single-site/compose.external-simulator.yml)使用的 [Dockerfile](../../../../deploy/single-site/Dockerfile.external-simulator) 仍锁定 `81d9c3c`。按默认配置构建会得到旧版本。复现上述公共组合时，在独立项目中使用已核验的 `vog-media/simulator:771a18f724f9` 镜像或同提交构建物，避免被默认构建覆盖，启动后复核实际版本。

## 国标停流和快速重开

日常用 Mock 协议对端和回调验证停流、重开、旧回调隔离和会话回收。下列公共自检和实帧步骤仅用于用户明确要求的国标重开真实验收。

[后端 #418](https://github.com/lunasaw/voglander/issues/418) 已由 [PR #420](https://github.com/lunasaw/voglander/pull/420) 修复。复验时保持同节点、同 `rtp` 应用、同通道和同流名。**零等待从确认资源全部回收后起算**，不省略正常的延迟回收。

**公共自检。** 确认通道空闲后，在 `$lab` 运行 `python3 -B check.py gb --twice`。脚本锁只约束同一脚本，外部客户端也要避开本轮通道。脚本检查心跳、目录、设备分页与直播列表的匿名拒绝，以及 ZLM 列表鉴权。它按以下顺序执行两次点播。

1. 查设备会话列表、目标 RTP 监听和媒体流，已有占用则退出。认证后用 `POST /api/v1/live/start` 点播，回读 `GET /api/v1/live/{streamId}` 的 Call-ID 和单个观看引用，核对 UDP 监听及 RTSP 在线状态。
2. 用 FFmpeg 经 RTSP/TCP 解码视频轨，每次至少 10 帧。脚本取 10 帧，要求尺寸为 160×90、帧摘要有变化、无错误且退出码为 0。仅凭退出码无法发现只出一帧的问题。
3. 用 `POST /api/v1/live/stop` 释放本次引用，轮询 `GET /api/v1/live/list`、ZLM `listRtpServer` 和 `getMediaList`。首次确认目标会话、监听和媒体流均已清空后立即重开。第二次也要确认回收，并核对两次 Call-ID 摘要不同。异常中断后先查占用，只清理自己的会话。

**专项验收。** 对被测后端执行相同时序。以下证据需从实际请求、信令、状态回读或关联测试另行采集，公共脚本不会自动验证。

- 查注册鉴权、目录刷新和心跳推进。匿名点播、停止均应返回 401，拒绝后状态不变。按 Call-ID 摘要关联 INVITE OK、ACK、RTP、ZLM Hook 和主动停流后的 BYE/200。
- 核对两次会话行 ID 不同，重开后数据库、Redis、列表和详情指向新通话，状态为 ACTIVE、引用为 1。旧回调不得对新会话发 BYE 或错误的 `live.closed`。最终核对数据库会话已关闭，Redis 无目标会话、引用和待关闭标记，详情返回 HTTP 200、业务码 `700004`。
- 记录最后一次确认资源清空到发起第二次点播的间隔，排除正常回收、网络传输和建流耗时。公共脚本按秒轮询，精确间隔需在请求端计时。需要延时对照时，在公共环境用 `python3 -B check.py gb --twice --gap 2`，或在隔离候选回收后等 2 秒重开。两种场景分别记次数和结果，延时通过不能替代零等待通过。

本次公共环境实测一组零等待，重开间隔 0.12 毫秒，两次各解出 10 帧，均收到 BYE 的 200 应答并正常回收。0.12 毫秒仅为这次观测值，不作验收门槛。该轮未追加延时对照。

## 交付与专项复跑

仅复跑用户指定的真实验收场景。将其结果与 Mock 接口契约测试及必需 CI 分开。

按[验收判据和报告模板](gates.md)记录候选完整 SHA、实际制品摘要、涉及的 Sip-Proxy/Starter 与 ZLM 版本、复用及隔离范围、命令、实跑项、未测项和清理结果。保留原始失败和相关正反例，分开记录协议模拟、真实硬件、HTTP 断言与解码证据。鉴权、报文和媒体地址脱敏。

涉及前端时另记匹配的前端 SHA，从正式入口观察用户可见结果。仓库根目录的 `.agents/skills/voglander-development/scripts/product-smoke.sh` 默认连跑三组，按[运行指南](runbook.md)选用，不能给后端小修追加跨端回归。验收不授予部署权限，也不替代真机认证。
