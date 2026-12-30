<div align="center">

# 🎥 Voglander

### 开箱即用的企业级视频监控与 AI 视觉平台（GB28181 / ONVIF / RTSP / GT1078）

[![Java](https://img.shields.io/badge/Java-17-orange?logo=openjdk)](https://openjdk.org/projects/jdk/17/)
[![Spring Boot](https://img.shields.io/badge/Spring%20Boot-3.5.3-brightgreen?logo=springboot)](https://spring.io/projects/spring-boot)
[![License](https://img.shields.io/badge/License-Apache--2.0-blue.svg)](LICENSE)
[![GitHub Stars](https://img.shields.io/github/stars/lunasaw/voglander?style=flat&color=yellow)](https://github.com/lunasaw/voglander/stargazers)
[![PRs Welcome](https://img.shields.io/badge/PRs-welcome-brightgreen.svg)](https://github.com/lunasaw/voglander/pulls)

[🚀 快速开始](#-快速开始) · [📸 界面截图](#-界面截图) · [📊 2万设备压测](#-20000-台国标信令压测实测) · [✅ 功能特性](#-功能特性) · [📖 文档总览](docs/README.md) · [📡 接口文档](https://oiwwkhlq1a.apifox.cn/) · [🖥️ 前端仓库](https://github.com/lunasaw/voglander-vben-frontend)

</div>

**Voglander** 是一个基于 **GB/T 28181、ONVIF、RTSP、GT1078** 标准实现的**开源企业级网络视频监控与流媒体平台**，支持海康、大华、宇视、中维等主流厂商的 IPC、NVR 接入，覆盖**多协议设备汇聚、浏览器无插件预览、设备/云端录像回放、多平台国标级联、AI 算法分析与电子地图事件追踪**完整业务闭环。

- 流媒体能力基于 [ZLMediaKit](https://github.com/ZLMediaKit/ZLMediaKit) 与自研 [zlm-spring-boot-starter](https://github.com/lunasaw/zlm-spring-boot-starter)
- 国标 SIP 信令与网关基于自研 [Sip-Proxy](https://github.com/lunasaw/Sip-Proxy)
- 管理控制台基于 Vue 3 + Vben Admin：[voglander-vben-frontend](https://github.com/lunasaw/voglander-vben-frontend)

<div align="center">

![Voglander 产品全景：20 秒一览设备接入、预览、录像、算法插件与地图事件追踪](docs/readme-assets/voglander-overview-20s.gif)

</div>

---

## 🎯 应用场景

- **浏览器无插件看监控**：摄像头 / NVR 接入后，浏览器直接通过 **HTTP-FLV / WebRTC** 低延迟实时预览、云台控制与双向语音对讲。
- **利旧与多协议统一汇聚**：同时接入 GB28181、ONVIF、RTSP / RTMP 拉流与推流，把分散在不同厂商、不同协议的视频源收口到一个平台。
- **多平台国标级联与跨区域调度**：支持上下级国标平台级联点播与录像回放（含将下级 ONVIF 通道通过国标级联上送），支持多区域媒体节点健康探测与编排。
- **设备录像 + 平台云录像双轨回看**：既可查询回放 NVR / IPC 本地录像，也可将视频流录制到平台云端，支持按时间窗检索与跨片段自动续播。
- **AI 视觉分析与地图事件工作台**：在监控之上直接挂载算法插件，发起在线扫描、持续观察或离线录像检索，命中事件自动落到高德地图与时间轴，点击即可查看抓拍与证据录像。
- **零设备国标协议联调**：内置同进程真实 SIP 自环「协议验证台」，开发与测试无需准备实体摄像头即可完整验证国标信令与出图链路。

---

## 🌟 核心特色（为什么选择 Voglander）

| 特色 | 说明 |
| --- | --- |
| **全开源 + 现代技术栈** | Java 17 + Spring Boot 3.5 + Vue 3 (Vben Admin)，GB28181 / ONVIF / 级联 / 双向对讲 / 云录像 / 电子地图 / 算法插件框架全部在 Apache-2.0 主仓开源。 |
| **视频平台 + AI 视觉 + 地图一体化** | 不只是“拉流看画面”，原生打通**算法插件管理 → 视觉任务模板 → 抓拍证据归档 → 高德卫星/道路地图落点与时间轴回看**。 |
| **内置 GB28181 协议验证台** | 业界少见的「设备端 ⇄ 平台端」同进程真实 SIP 自环（5061 ⇄ 5060），一屏直观看见注册、PTZ 解析、目录回包、RTP 建流到浏览器首帧。 |
| **高并发与多节点工程底座** | `deviceId` 16 分片无锁异步事件管线（SIP 线程零阻塞）、SSE + Redis Pub/Sub 跨节点实时推送、区域媒体节点健康探测与租约恢复。 |
| **真正开箱即用** | 提供 **Docker Compose 一键体验**（自带 FFmpeg 模拟设备）；本地开发默认内嵌 **SQLite 零配置启动**，生产平滑切换 MySQL / PostgreSQL。 |
| **设备接入与国标** | 接入 GB28181 设备，查看注册与目录，按通道实时点播、查询设备录像和下发控制指令。协议验证台展示 SIP、RTP 和浏览器首帧之间的关联。 |
| **拉流代理与媒体预览** | 维护 RTSP 等代理源和媒体节点，查看流和在线状态。支持的 RTSP 源可暂停、恢复、按秒跳转和调倍速；浏览器可切换 HTTP-FLV 与 WebRTC，RTSP 由相应客户端播放。 |
| **设备录像与平台云录像** | 设备录像从设备查询；平台云录像来自点播期间生成的文件。按时间范围查询云端归档，凭有效票据播放，相邻片段可顺序续播。 |
| **算法插件** | 在「插件管理」启停合成视频分析，查看模型版本、存储、机位和运行日志。示例用 ZLMediaKit 抓拍和 YOLO 检测，证据可配置存入本地或 MinIO。示例不接受真人照片或外部摄像头作为输入。 |
| **设备地图** | 按行政区浏览 GB28181 与 ONVIF 设备，联动定位本区机位，查看设备状态与最近上报位置。 |
| **视觉任务与地图追踪** | 按任务模板发起一次在线扫描、持续观察或离线录像检索。命中事件落到高德道路或卫星地图，点位与时间轴可打开抓拍、机位画面或回放；没有新观测时不补画行走轨迹。 |

上表所列 RTSP 源的暂停、恢复、按秒跳转和调倍速，不能泛化为任意 ONVIF Profile G 设备都能在同一回放会话内连续跳转；该能力取决于设备、媒体服务与实际验证的场景。

---

## 📸 界面截图

### 设备地图

![设备地图 · 左侧行政区与 GB28181／ONVIF 设备列表，右侧高德地图定位浦东新区示例机位（1920×1080）](docs/readme-assets/voglander-device-map-1080p.png)

*1920×1080 界面实拍。点击行政区可筛选并适配该区机位，地图使用高德真实底图，点位来自启动示例设备。*

### 1. 视频监控、流媒体与国标级联

<table>
  <tr>
    <td align="center"><img src="docs/readme-assets/screens/02-gb28181-device-registration.png" alt="GB28181 设备注册与列表" /><br/><b>GB28181 设备注册与列表</b></td>
    <td align="center"><img src="docs/readme-assets/screens/03-gb28181-cascade-live.png" alt="国标级联点播" /><br/><b>国标级联点播（上级调下级通道）</b></td>
  </tr>
  <tr>
    <td align="center"><img src="docs/readme-assets/screens/06-http-flv-live.png" alt="HTTP-FLV 实时预览" /><br/><b>HTTP-FLV 实时预览</b></td>
    <td align="center"><img src="docs/readme-assets/screens/07-webrtc-live.png" alt="WebRTC 实时预览" /><br/><b>WebRTC 低延迟预览</b></td>
  </tr>
  <tr>
    <td align="center"><img src="docs/readme-assets/screens/08-device-side-recording.png" alt="设备侧录像及回看" /><br/><b>设备侧录像查询与回看</b></td>
    <td align="center"><img src="docs/readme-assets/screens/09-cloud-recording-playback.png" alt="平台云端录像回看" /><br/><b>平台云端录像回看</b></td>
  </tr>
  <tr>
    <td align="center"><img src="docs/readme-assets/screens/10-cross-segment-recording.png" alt="录像跨段自动续播" /><br/><b>录像跨段自动续播</b></td>
    <td align="center"><img src="docs/readme-assets/screens/11-gb28181-two-way-talk.png" alt="GB28181 双向对讲" /><br/><b>GB28181 双向语音对讲</b></td>
  </tr>
</table>

### 2. AI 算法插件、电子地图工作台与协议验证台

<table>
  <tr>
    <td align="center"><img src="docs/readme-assets/screens/01-map-satellite-overview.jpg" alt="高德卫星地图与视觉任务" /><br/><b>高德卫星地图与机位事件总览</b></td>
    <td align="center"><img src="docs/readme-assets/screens/12-algorithm-plugin-management.png" alt="算法插件管理" /><br/><b>算法插件管理</b></td>
  </tr>
  <tr>
    <td align="center"><img src="docs/readme-assets/screens/13-vision-task-templates.png" alt="视觉任务模板" /><br/><b>视觉任务模板（扫描 / 持续 / 离线检索）</b></td>
    <td align="center"><img src="docs/readme-assets/screens/14-synthetic-hit-and-evidence.jpg" alt="算法命中与证据" /><br/><b>算法命中与抓拍证据</b></td>
  </tr>
  <tr>
    <td align="center"><img src="docs/readme-assets/screens/17-v11-timeline-evidence-replay.png" alt="事件时间轴与证据录像" /><br/><b>事件时间轴与证据录像回看（V11 离线验收）</b></td>
    <td align="center"><img src="docs/readme-assets/screens/15-gb28181-protocol-lab.png" alt="GB28181 协议验证台" /><br/><b>GB28181 协议验证台（同进程 SIP 自环）</b></td>
  </tr>
</table>

### 3. ZLM 多中心与天眼实况追踪（1080p）

<table>
  <tr>
    <td align="center"><img src="docs/readme-assets/screens/18-zlm-regional-policy-1080p.webp" alt="集群编排中的 ZLM 节点区域、设备归属和备用区域" /><br/><b>ZLM 多中心：节点区域、设备归属与有序回退</b></td>
    <td align="center"><img src="docs/readme-assets/screens/18b-zlm-allocation-audit-1080p.webp" alt="区域媒体会话绑定和策略变更审计" /><br/><b>会话绑定、选路原因与策略审计</b></td>
  </tr>
</table>

多中心由 Voglander 给 ZLM 节点分配区域；ZLM 的 `mediaServerId` 只标识节点。以上编排页面用模拟数据演示。两台实际 ZLM 的模拟设备验收见[后端 #136](https://github.com/lunasaw/voglander/pull/136)与[前端 #45](https://github.com/lunasaw/voglander-vben-frontend/pull/45)。两端已合入主线，区域调度默认关闭。

<details>
<summary>天眼 V11：实时跟随与证据回看（1080p，合成演练）</summary>

<table>
  <tr>
    <td align="center"><img src="docs/readme-assets/screens/19-tianyan-live-follow-1080p.webp" alt="跟随最新、机位最后一次抓拍和实时观察时间轴" /><br/><b>实时跟随：最后一次命中与事件时间轴</b></td>
    <td align="center"><img src="docs/readme-assets/screens/20-tianyan-evidence-review-1080p.webp" alt="历史命中和浏览器解码的合成证据录像" /><br/><b>历史回看：抓拍与对应证据录像</b></td>
  </tr>
</table>

截图为浏览器原生 1920×1080，非旧图放大；录像为合成测试素材。此组来自前后端配对验收的底图不可用模式，不作为高德地图展示。真实高德底图和机位间参考路线另有[组件验收记录](https://github.com/lunasaw/voglander-vben-frontend/pull/43)，参考路线不是实际轨迹。

</details>

> 截图均来自隔离验收环境的真实全屏界面（使用合成视频与模拟设备）；更多截图与来源说明见 [产品素材索引](docs/readme-assets/README.md)。

---

## 📊 20,000 台国标信令压测实测

基于 **16 分片无锁异步事件管线 + Redis 批量缓存**，在隔离实验环境（PostgreSQL 17 + Redis，UVP v1.4.2 真实 UDP 国标信令）完成了 **20,000 台 GB28181 设备**长周期稳态压测：

| 指标 | 实测结果 | 说明 |
| --- | --- | --- |
| **在线规模与稳态时长** | **20,000 台连续稳态 36 分 10 秒** | 5 秒采样全量达标：设备全部在线、目录一致、心跳均在 125s 时效内 |
| **SIP 信令吞吐** | **注册/续约 260,000 笔 · 心跳 719,900 笔** | 0 事务失败，0 观测到的内核 UDP 收发缓冲丢包 |
| **满载业务交互** | **Catalog / DeviceStatus 各 20/20 通过** | 满载下控制台分页、筛选、详情与目录查询写回均正常响应 |
| **生命周期闭环** | **100 台同 ID 注销重连 + 20,000 台全量注销归零** | 重连期间其余 19,900 台在线不受影响 |
| **JVM 驻留内存峰值** | **约 2,949 MiB RSS** | 应用进程实测值（不含外部数据库与 Redis） |

<table>
  <tr>
    <td align="center"><img src="docs/benchmarks/gb28181-pg12-20k-20261206/verified-20k-lifecycle.svg" alt="20,000 台增长与稳态曲线" /><br/><b>20,000 台增长、稳态与注销全周期曲线</b></td>
    <td align="center"><img src="docs/benchmarks/gb28181-pg12-20k-20261206/verified-20k-resources.svg" alt="应用与 Redis 内存曲线" /><br/><b>应用 JVM 与 Redis 实际驻留内存曲线</b></td>
  </tr>
</table>

> 说明：以上为 **20,000 台国标信令容量、后台交互与落库**实测数据（非 20,000 路并发视频媒体流），生产实际承载取决于服务器硬件与网络带宽。完整报告与结构化验收门控见 [20,000 台国标信令压测报告](docs/benchmarks/gb28181-pg12-20k-20261206/README.md) · [验收数据 JSON](docs/benchmarks/gb28181-pg12-20k-20261206/verified-gates.json)。

---

## ✅ 功能特性

<table>
  <tr>
    <td width="50%" valign="top">
      <b>📡 多协议设备接入</b><br/><br/>
      • <b>GB28181</b>：注册鉴权、心跳、目录/位置/告警订阅、PTZ 云台、双向对讲<br/>
      • <b>ONVIF</b>：主码流预览、设备原生录像回看、级联转国标上送<br/>
      • <b>RTSP / RTMP</b>：拉流与推流代理，支持暂停 / 跳转 / 倍速<br/>
      • <b>GT1078</b>：统一协议接入层，平滑扩展行业设备
    </td>
    <td width="50%" valign="top">
      <b>🎬 实时预览与媒体集群</b><br/><br/>
      • <b>浏览器无插件播放</b>：一键切换 <code>HTTP-FLV</code> 与 <code>WebRTC</code><br/>
      • <b>多协议分发</b>：同步输出 RTSP / HTTP-FLV / WebRTC 流地址<br/>
      • <b>ZLM 多节点调度</b>：负载均衡 + Hook 事件驱动状态自动同步<br/>
      • <b>区域媒体编排</b>：区域租约调度、节点健康探测与失联自愈
    </td>
  </tr>
  <tr>
    <td width="50%" valign="top">
      <b>📼 双轨录像与国标级联</b><br/><br/>
      • <b>设备侧录像</b>：按时间窗检索 IPC / NVR 本地录像并在线回放<br/>
      • <b>平台云端录像</b>：自动归档、票据安全播放、<b>跨段自动续播</b><br/>
      • <b>上下级国标级联</b>：上级平台直接点播与回放下级通道<br/>
      • <b>跨协议级联</b>：下级 ONVIF 通道透明转为国标上送
    </td>
    <td width="50%" valign="top">
      <b>🤖 AI 算法插件与地图追踪</b><br/><br/>
      • <b>算法插件管理</b>：一键启停、模型版本、本地 / MinIO 存储<br/>
      • <b>视觉任务模板</b>：单次在线扫描、持续观察、离线录像检索<br/>
      • <b>高德电子地图</b>：道路/卫星图层、机位与国标位置落点<br/>
      • <b>事件时间轴</b>：命中自动落图，一键直达抓拍与证据录像
    </td>
  </tr>
  <tr>
    <td width="50%" valign="top">
      <b>🧪 GB28181 协议验证台</b><br/><br/>
      • <b>同进程 SIP 自环</b>：内置 UA(5061) ⇄ Server(5060) 真实报文<br/>
      • <b>全链路一屏可视</b>：注册、PTZ 解析、目录、RTP 到浏览器首帧<br/>
      • <b>生产安全门控</b>：仅 <code>lab</code> profile 激活，生产默认关闭
    </td>
    <td width="50%" valign="top">
      <b>🏗️ 高并发与企业级底座</b><br/><br/>
      • <b>16 分片事件引擎</b>：同设备串行 + 跨设备无锁，2 万设备稳态<br/>
      • <b>SSE 实时总线</b>：Redis Pub/Sub 跨节点扇出，毫秒触达前端<br/>
      • <b>安全与可观测</b>：RBAC、限流防重、SkyWalking、OpenAPI<br/>
      • <b>多库开箱即用</b>：SQLite 零配置启动，生产切 MySQL / PostgreSQL
    </td>
  </tr>
</table>

---

## 🚀 快速开始

在另一台 Apple 芯片 Mac 上复现已验收的人员检测，可直接使用 [P0 离线演示包](deploy/single-site/vision-kit/README.md)。解压后运行 `Start.command`，默认入口 `19666`，包内自带在线机位、素材和模型。

### 方式一：Docker Compose 单站点（含前后端、Redis 和 ZLM）

1. 准备 Docker 与 Compose v2，签出匹配版本的 [后端](https://github.com/lunasaw/voglander) 和 [前端](https://github.com/lunasaw/voglander-vben-frontend)。
2. 按 [单站点部署指南](deploy/single-site/README.md) 填写本地环境凭证及前端路径，在 `deploy/single-site` 目录启动：

```bash
docker compose up --build -d --wait
```

3. 打开 [http://127.0.0.1:8080](http://127.0.0.1:8080) 登录控制台。首次启动默认补充[离线设备示例](deploy/single-site/README.md#首次启动与数据卷)。在线模拟设备和[合成分析插件](plugins/synthetic-vision/README.md)需单独启用。Apple Silicon 上的持续人员检测见[单节点部署指南](deploy/single-site/VISION-RUNTIME.md)。地图配置见[高德事件地图](deploy/single-site/README.md#高德事件地图)。

### 方式二：本地源码启动（SQLite 零配置，适合二次开发）

使用 JDK 17、Maven 和本机 Redis（默认 `127.0.0.1:6379`）。默认 SQLite 路径为 JVM 工作目录下的 `app.db`。要复用已有站点，请先[核对端口和数据目录](deploy/single-site/VISION-RUNTIME.md#端口和数据目录)。

```bash
git clone https://github.com/lunasaw/voglander.git
cd voglander

# 启动后端（自动创建本地 SQLite app.db，无需安装数据库即可运行）
mvn spring-boot:run -pl voglander-web

# 如需同时开启 GB28181 协议验证台：
mvn spring-boot:run -pl voglander-web -Dspring-boot.run.profiles=dev,repo,inte,lab
```

未覆盖端口时，后端服务在 `http://127.0.0.1:8181`，Swagger 在 `http://127.0.0.1:8181/swagger-ui.html`。配合 web-antd 开发服务时，按[本机启动约定](docs/development/gb-local-integration.md#启动重启和检查)使用 `19666` 入口和 `19818` 后端。

### 生产部署（MySQL & 多节点集群）

- **切换 MySQL**：创建数据库 `voglander` → 导入 `sql/voglander.sql` → 修改 `voglander-web/src/main/resources/application-repo.yml`。
- **多节点集群**：在 `application-inte.yml` 配置唯一 `gateway.node-id`、`gateway.gb28181.store.type: redis`（跨节点 INVITE 回包路由）及 `sip.server.external-ip`（VIP）。

---

## 🏗️ 系统架构与技术栈

![系统架构（1.0.7 快照）](docs/readme-assets/architecture-1.0.7.png)

| 类别 | 选型 | 版本 |
| --- | --- | --- |
| 运行时与框架 | Java / Spring Boot | 17 / 3.5.3 |
| ORM 与数据库 | MyBatis-Plus / SQLite · MySQL · PostgreSQL | 3.5.5 / 内嵌 · 8.2.0 · 42.7.3 |
| 缓存与集群 | Redis | 6.0+ |
| 国标 SIP 网关 | [sip-gateway-spring-boot-starter](https://github.com/lunasaw/Sip-Proxy) | 1.8.10 |
| 媒体服务封装 | [zlm-spring-boot-starter](https://github.com/lunasaw/zlm-spring-boot-starter) | 1.0.12 |
| 序列化与可观测 | FastJSON2 / SkyWalking / SpringDoc OpenAPI / JaCoCo | latest / 9.1.0 / 2.8.9 / 0.8.11 |

---

## 📚 文档与测试导航

| 主题 | 文档入口 |
| --- | --- |
| 文档索引 | [文档总览](docs/README.md) · [开发指南](docs/development/README.md) · [测试规范](docs/development/testing/README.md) · [验收记录](docs/acceptance/README.md) · [压测报告](docs/benchmarks/README.md) |
| 架构与开发 | [系统架构总览](docs/architecture/overview.md) · [区域媒体编排](docs/architecture/regional-media-workbench.md) · [开发工作流](docs/development/workflow.md) · [Apifox 接口文档](https://oiwwkhlq1a.apifox.cn/) |
| 部署与插件 | [单站点 Docker 部署](deploy/single-site/README.md) · [AI 算法插件示例](plugins/synthetic-vision/README.md) |
| 协议与验收 | [协议验证台](scripts/lab-e2e/README.md) · [2万设备压测报告](docs/benchmarks/gb28181-pg12-20k-20261206/README.md) · [双平台级联演练](scripts/cascade-e2e/README.md) · [独立信令验证](deploy/single-site/tests/SIGNALING-INDEPENDENT.md) · [国标位置与地图验收](docs/acceptance/gb28181-map.md) |
| 前端与发布 | [视觉工作台演示](https://github.com/lunasaw/voglander-vben-frontend/tree/dev/docs/vision-mission-console) · [跨段回放验收](https://github.com/lunasaw/voglander-vben-frontend/tree/dev/docs/acceptance/47098910413) · [Releases](https://github.com/lunasaw/voglander/releases) · [Issues](https://github.com/lunasaw/voglander/issues) |

小 Bug 每次只跑[关联测试](scripts/backend-regression/README.md)，按方法核对实际执行与结果。全量和覆盖率命令只用于完整回归。

```bash
mvn test -pl voglander-web -am -Dtest=ConfigBootSmokeTest#inteYaml_noDuplicateKeys_loadsClean -Dsurefire.failIfNoSpecifiedTests=false # 关联方法示例
mvn test                         # 运行全部后端测试
mvn test -pl voglander-web -am -Dtest=DeviceChannelManagerTest -Dsurefire.failIfNoSpecifiedTests=false # 运行单个测试类
./generate-coverage-report.sh    # 生成 JaCoCo 聚合覆盖率报告
```

---

## 🔗 相关项目与许可证

- [voglander-vben-frontend](https://github.com/lunasaw/voglander-vben-frontend) — 配套 Vue 3 管理控制台
- [Sip-Proxy](https://github.com/lunasaw/Sip-Proxy) — GB28181 SIP 协议通信框架（SIP 基础层）
- [zlm-spring-boot-starter](https://github.com/lunasaw/zlm-spring-boot-starter) — ZLMediaKit Spring Boot Starter（媒体流基础层）

本项目主应用基于 [Apache-2.0](LICENSE) 开源；独立合成分析服务及模型训练代码的授权以 [插件文档](plugins/synthetic-vision/README.md#模型与自动验收) 为准。

**如果 Voglander 对你有帮助，欢迎点一个 ⭐ Star 支持开源！**
