<div align="center">

# Voglander

**从设备接入、拉流与录像，到算法任务和地图追踪**

在一个控制台里管理设备和流媒体，从实时预览与录像回放，到算法任务、地图机位和事件证据。

[![Java 17](https://img.shields.io/badge/Java-17-orange?logo=openjdk)](https://openjdk.org/projects/jdk/17/)
[![Apache-2.0](https://img.shields.io/badge/License-Apache--2.0-blue.svg)](LICENSE)
[![GitHub Stars](https://img.shields.io/github/stars/lunasaw/voglander?style=flat)](https://github.com/lunasaw/voglander/stargazers)

[快速开始](#快速开始) · [功能与文档](#功能与文档) · [前端仓库](https://github.com/lunasaw/voglander-vben-frontend) · [问题反馈](https://github.com/lunasaw/voglander/issues)

![Voglander 产品全景：20 秒浏览设备接入、拉流代理、FLV／WebRTC、录像、算法插件与地图追踪](docs/readme-assets/voglander-overview-20s.gif)

[静态产品总览](docs/readme-assets/voglander-overview-preview.jpg) · [地图与事件特写](docs/readme-assets/voglander-map-preview.jpg)

</div>

> **20 秒，20 张真实界面截图，每秒一张。** 使用隔离环境中的合成视频和测试机位，不展示真人跟踪。红色点位表示带时间戳的机位事件；虚线是高德规划的参考路线，不是实际行走轨迹。

## 产品能力

| 模块 | 可以做什么 |
| --- | --- |
| **设备接入与国标** | 接入 GB28181 设备，查看注册与目录，按通道实时点播、查询设备录像和下发控制指令。协议验证台展示 SIP、RTP 和浏览器首帧之间的关联。 |
| **拉流代理与媒体预览** | 维护 RTSP 等代理源和媒体节点，查看流和在线状态。支持的 RTSP 源可暂停、恢复、按秒跳转和调倍速；浏览器可切换 HTTP-FLV 与 WebRTC，RTSP 由相应客户端播放。 |
| **设备录像与平台云录像** | 设备录像从设备查询；平台云录像来自点播期间生成的文件。按时间范围查询云端归档，凭有效票据播放，相邻片段可顺序续播。 |
| **算法插件** | 在「插件管理」启停合成视频分析，查看模型版本、存储、机位和运行日志。示例用 ZLMediaKit 抓拍和 YOLO 检测，证据可配置存入本地或 MinIO。示例不接受真人照片或外部摄像头作为输入。 |
| **设备地图** | 按行政区浏览 GB28181 与 ONVIF 设备，联动定位本区机位，查看设备状态与最近上报位置。 |
| **视觉任务与地图追踪** | 按任务模板发起一次在线扫描、持续观察或离线录像检索。命中事件落到高德道路或卫星地图，点位与时间轴可打开抓拍、机位画面或回放；没有新观测时不补画行走轨迹。 |

上表所列 RTSP 源的暂停、恢复、按秒跳转和调倍速，不能泛化为任意 ONVIF Profile G 设备都能在同一回放会话内连续跳转；该能力取决于设备、媒体服务与实际验证的场景。

GIF 顺序：**0–3 秒** 地图总览与设备接入 · **3–7 秒** 拉流和播放器 · **7–11 秒** 录像与跨段回放 · **11–14 秒** 插件与任务 · **14–20 秒** 事件、地图与证据。

后端使用 Java 17 / Spring Boot，配合 ZLMediaKit、Redis 和 SQLite / MySQL / PostgreSQL；管理界面在独立的 Vben 前端仓库。具体设备兼容性以目标设备及对应版本的实际验收为准。

### 设备地图

![设备地图 · 左侧行政区与 GB28181／ONVIF 设备列表，右侧高德地图定位浦东新区示例机位（1920×1080）](docs/readme-assets/voglander-device-map-1080p.png)

*1920×1080 界面实拍。点击行政区可筛选并适配该区机位，地图使用高德真实底图，点位来自启动示例设备。*

## 快速开始

1. 准备 Docker 和 Compose v2，签出**匹配版本**的 [后端](https://github.com/lunasaw/voglander)和[前端](https://github.com/lunasaw/voglander-vben-frontend)。
2. 按[单站点部署](deploy/single-site/README.md)填写本地环境文件的随机凭证及前端目录，从 **deploy/single-site** 启动：

   ~~~bash
   docker compose up --build -d --wait
   ~~~

3. 默认从[本地控制台](http://127.0.0.1:8080)登录。没有实体设备，可按部署文档启用 FFmpeg 模拟设备；要体验算法和地图时再分别配置[合成分析插件](plugins/synthetic-vision/README.md)和[高德事件地图](deploy/single-site/README.md#高德事件地图)。普通部署不会自动开启实验插件。

默认回环配置只用于本机验证，不要把测试管理端口、实验环境或私密配置暴露到公网。

## 功能与文档

| 想了解 | 从这里开始 |
| --- | --- |
| 视觉任务与工作台 | [工作台演示](https://github.com/lunasaw/voglander-vben-frontend/tree/dev/docs/vision-mission-console) · [任务验收](https://github.com/lunasaw/voglander-vben-frontend/tree/dev/docs/vision-task-acceptance) |
| 地图坐标和位置上报 | [国标位置与地图验收](doc/GB28181-MAP-ACCEPTANCE.md) |
| 国标协议与媒体测试 | [协议验证台](scripts/lab-e2e/README.md) · [独立设备信令验证](deploy/single-site/tests/SIGNALING-INDEPENDENT.md) · [端到端验收 Skill](.agents/skills/voglander-e2e/SKILL.md) |
| ZLMediaKit 兼容验证 | [跨文件回放与代理源控制验收](https://github.com/lunasaw/voglander-vben-frontend/tree/dev/docs/acceptance/47098910413) |
| 架构和开发 | [当前架构](doc/architecture/current/ARCHITECTURE-OVERVIEW.md) · [开发工作流](doc/DEVELOPMENT_WORKFLOW.md) · [API 文档](https://oiwwkhlq1a.apifox.cn/) |
| 依赖、版本与问题 | [Maven 依赖版本](pom.xml) · [版本发布](https://github.com/lunasaw/voglander/releases) · [GitHub Issues](https://github.com/lunasaw/voglander/issues) |

开发环境用 **mvn test** 运行后端测试；前端按锁文件安装依赖后运行类型检查和构建。视频变更请另外实际解码画面，不要只看 HTTP 或 SIP 成功回执。

## 相关项目与许可证

[Voglander Vben 前端](https://github.com/lunasaw/voglander-vben-frontend) · [Sip-Proxy](https://github.com/lunasaw/Sip-Proxy) · [ZLM Spring Boot Starter](https://github.com/lunasaw/zlm-spring-boot-starter)

主应用使用 [Apache-2.0](LICENSE)；独立合成分析服务及模型训练代码的授权以[插件文档](plugins/synthetic-vision/README.md#模型与自动验收)为准。
