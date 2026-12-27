# Voglander 文档总览

[项目首页](../README.md) · [快速开始](../README.md#-快速开始) · [单站点部署](../deploy/single-site/README.md) · [开发指南](development/README.md)

了解系统从[架构总览](architecture/overview.md)开始。排查具体问题时，先找对应的专题，再核对报告里的版本、环境和未验证项。

## 按任务查找

| 要做的事 | 推荐入口 |
| --- | --- |
| 修改后端或补测试 | [开发工作流](development/workflow.md) · [测试选型与排错](development/testing/README.md) · [项目经验](development/project-experience.md) |
| 了解协议实验室、设备诊断与旧功能迁移范围 | [Device Simulator 与 Voglander 产品需求文档](product/protocol-lab-and-device-diagnostics-prd.md) |
| 诊断启动状态、调整业务开关 | [运行设置与启动诊断](architecture/business-runtime-and-startup-analysis.md) · [本机启动与集群验收](acceptance/mac-startup-cluster-20261208.md) |
| 接入设备或排查播放 | [国标协议验证台](../scripts/lab-e2e/README.md) · [ONVIF 设备与实验室](acceptance/onvif/README.md) · [区域媒体选路](architecture/regional-media-workbench.md) · [双平台级联](../scripts/cascade-e2e/README.md) |
| 核对移动侦测事件的计数、状态与存储 | [设备感知事件契约 V1.0](contracts/device-event/v1/README.md) · [评审记录](contracts/device-event/v1/README.md#评审记录) · [三库建表脚本](contracts/device-event/v1/README.md#建表脚本附录) |
| 管理长任务和图像采集 | [任务分层](architecture/overview.md#业务长任务内核分层) · [迁移与运维](architecture/task-and-image-operations.md) · [区划与通道绑定](image-collection-regions.md) · [区域采集规则](architecture/image-collection-region-rules.md) |
| 查看图像和地图的历史方案 | [设备地图](acceptance/gb28181-map.md) · [天眼 V11 与视觉插件](architecture/README.md#天眼与视觉插件) · [合成演练契约](contracts/tianyan/v1/README.md) |
| 评估信令或媒体容量 | [2 万台国标信令](benchmarks/gb28181-pg12-20k-20261206/README.md) · [单节点媒体并发](benchmarks/media-fanout-loopback-20261206/README.md) |

## 按资料类型查找

| 索引 | 收录范围 |
| --- | --- |
| [专题架构](architecture/README.md) | 运行设置、设备与级联、图像采集、区划、视觉插件和事件存储 |
| [设计与实施计划](superpowers/README.md) | 按日期保存的需求背景、技术方案和实施清单 |
| [验收记录](acceptance/README.md) | 测试前提、操作、候选版本、结果及未覆盖场景 |
| [压测与恢复报告](benchmarks/README.md) | 信令和媒体容量、故障恢复、阶段报告与原始数据 |
| [产品素材](readme-assets/README.md) | 首页动图、地图、设备、播放及事件回看截图 |
| [开发指南](development/README.md) | 开发工作流、项目经验、分层测试规范与排错 |

旧版设计、计划与报告可在[整理前的 Git 快照](https://github.com/lunasaw/voglander/tree/e7fb879fba580b65557e15341863c265a7401004/doc)中按版本查阅。

## 维护约定

- 文档统一放在 `docs/`，按主题维护。多个主题共用的内容保留一份，在各入口互链。变更提案和任务清单见 [OpenSpec](../openspec/changes/)。
- 报告和配套截图、曲线、原始数据放在一起。报告注明环境、版本和验证范围，保留失败和未验证项。
- 新增资料时更新相应索引。移动文件前检查引用，尤其是[架构测试](../voglander-web/src/test/java/io/github/lunasaw/voglander/architecture/TaskContractDependencyArchitectureTest.java)、[图像采集工作流](../.github/workflows/image-collection-region-e2e.yml)和[契约检查](../.github/workflows/tianyan-contract.yml)依赖的路径。
