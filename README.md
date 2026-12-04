<div align="center">

# Voglander

**视频接入、地图事件追踪与算法任务工作台**

把机位、检测事件和原始视频放到同一张地图上。从地图点位找到事件，从时间轴打开抓拍、实时预览或录像回放。

[![Java 17](https://img.shields.io/badge/Java-17-orange?logo=openjdk)](https://openjdk.org/projects/jdk/17/)
[![Apache-2.0](https://img.shields.io/badge/License-Apache--2.0-blue.svg)](LICENSE)
[![GitHub Stars](https://img.shields.io/github/stars/lunasaw/voglander?style=flat)](https://github.com/lunasaw/voglander/stargazers)

[快速开始](#快速开始) · [功能与文档](#功能与文档) · [前端仓库](https://github.com/lunasaw/voglander-vben-frontend) · [问题反馈](https://github.com/lunasaw/voglander/issues)

![Voglander 十秒演示：高德卫星地图、事件时间轴、关联回放与插件管理](docs/readme-assets/voglander-10s.gif)

[查看静态截图](docs/readme-assets/voglander-map-preview.jpg)

</div>

> 演示由真实控制台截图剪辑，使用隔离环境中的合成视频和测试机位，不展示真人跟踪。红色点位表示带时间戳的机位事件；虚线是高德规划的参考路线，不是实际行走轨迹。

## 先看这三件事

| 能力 | 可以做什么 |
| --- | --- |
| **地图事件追踪** | 在高德道路或卫星底图查看有坐标的机位事件。选中点位或时间轴条目，查看原始抓拍及对应机位的实时画面或录像。没有新观测时不补画假轨迹；底图异常时仍可在时间轴查看证据。 |
| **算法插件** | 在独立的「插件管理」页启停合成视频分析，查看模型版本、存储、机位状态和运行日志。示例通过 ZLMediaKit 抓拍、YOLO 检测，证据可经部署配置使用本地存储或 MinIO。示例不接受真人照片或外部摄像头作为输入。 |
| **任务管理** | 在「视觉任务」使用模板发起单次在线扫描、持续在线任务或离线录像检索。任务、进度和事件可查询；地图和时间轴展示任务产出的事件。 |

## 视频与设备底座

- **GB28181**：注册、目录、设备控制、实时点播与设备录像。协议验证台使用真实 SIP 报文；独立模拟器用于区分设备侧执行和平台侧回包。
- **ZLMediaKit**：流管理、拉流/推流代理、截图、录制与 Hook；浏览器预览可用 HTTP-FLV、WebRTC，RTSP 由相应客户端播放。支持的 RTSP 代理源可暂停、恢复、跳转和调倍速。
- **两类录像分开**：设备录像由国标设备返回；云录像是平台在点播期间录制的文件，支持按时间查找、凭有效票据回放和按片段续播。
- **系统组成**：Java 17 / Spring Boot，SQLite、MySQL 或 PostgreSQL，Redis 与独立 Vben 前端。其他协议的适配范围以当前实现和实际设备验收为准。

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
