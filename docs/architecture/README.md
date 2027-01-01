# 专题架构

[模块边界与四种关系](boundaries.md) · [统一开发规范](../development/README.md)

[文档总览](../README.md) · [系统架构与时序图](overview.md) · [设计与实施计划](../superpowers/README.md)

## 业务设置、设备与级联

| 主题 | 设计和使用边界 | 相关记录 |
| --- | --- | --- |
| 业务设置 | [持久化开关与启动诊断](business-runtime-and-startup-analysis.md)，区分已配置、可用和不可用 | [启动与集群](../acceptance/mac-startup-cluster-20261208.md) |
| IPTV | [元数据目录、查询和同步](iptv-api-integration.md) | [三库升级、授权和回退](../../sql/migration/1.0.39-IPTV-CATALOG.md) |
| 录像计划 | [周时段、运行归属和三库回退](recording-plans.md) | [需求 #483](https://github.com/lunasaw/voglander/issues/483) |
| ONVIF | [网络设置与发现范围](onvif-network-business-settings.md) | [设备管理与实验室](../acceptance/onvif/README.md) |
| 设备感知事件 | [移动侦测契约 V1.0](../contracts/device-event/v1/README.md)，涵盖国标瞬时事件与 ONVIF 持续事件 | [存储设计与建表脚本](../contracts/device-event/v1/README.md#三份完整-ddl) · [评审记录](../contracts/device-event/v1/README.md#评审记录) |
| 区域媒体 | [节点选择、回退与会话租约](regional-media-workbench.md) | [区域调度](../benchmarks/regional-media-20261206/README.md) · [节点恢复](../benchmarks/regional-media-20261206/node-health.md) |
| 节点流量 | [ZLM 回调开关、节点名单和统计口径](zlm-flow-report.md) | [Mock 接口选测](../../.github/backend-tests/436.json) |
| 国标级联 | [上下级关系与会话处理](../cascade/README.md) | [录像控制与预览租约](../benchmarks/cascade-replay-20261206/README.md) |

级联受管准入的历史分析与协议草案见[受管准入方案](../cascade/README.md#受管准入方案)。

## 长任务、图像采集与区划

1. 从[业务长任务分层](overview.md#业务长任务内核分层)了解模块职责，任务创建、重试和补偿见[引擎详细设计](../../openspec/changes/add-durable-business-task-engine/design.md)。
2. 图像采集的存储和任务流程见[基础能力设计](../superpowers/specs/2026-07-14-voglander-image-asset-collection-design.md)与[详细设计](../../openspec/changes/add-image-asset-collection/design.md)。升级前核对[长任务与图像采集的迁移、存储和回滚](task-and-image-operations.md)。
3. 配置区域采集时，先核对[离线目录覆盖与替换](administrative-region-offline-seed.md)和[目录来源与授权](tianyan-region-catalog-provenance.md)，再查[通道绑定与历史快照](../image-collection-regions.md)及[规则保存和调度条件](image-collection-region-rules.md)。已保存规则能否产图，还取决于调度开关、权限和在线通道。

## 天眼与视觉插件

| 主题 | 阅读顺序 |
| --- | --- |
| 天眼 V11 | [交付目标](tianyan-v11-release-goal.md) → [产品化方案](tianyan-v11-productization.md) → [存储与地图查询](tianyan-v11-storage.md) → [实现评审](tianyan-v11-implementation-review.md) |
| 合成演练 | [契约说明](../contracts/tianyan/v1/README.md) · [OpenAPI](../contracts/tianyan/v1/openapi.json) · [SSE 事件结构](../contracts/tianyan/v1/feed.schema.json) · [广东合成样本](../contracts/tianyan/v1/fixtures/guangdong.synthetic.json) · [配对样本](../contracts/tianyan/v1/fixtures/paired-lab-v1.json) · [静态检查脚本](../contracts/tianyan/v1/check_contract.py) |
| 插件管理 | [任务设计器、执行历史与实例控制](vision-plugin-flows.md) |
| Python 视觉插件 | [运行时计划](../superpowers/plans/2026-12-08-vision-python-plugin-runtime.md) → [P1 注册与发布](vision-plugin-registry-phase-1.md) → [P2 私有制品接收](vision-plugin-intake-p2.md) → [LiteFlow Runtime 设计](../superpowers/specs/2026-12-29-vision-plugin-runtime-liteflow-design.md) |

查阅[视觉插件与天眼阶段记录](../acceptance/README.md#视觉插件与天眼)时，请区分接口契约、合成演练和实际部署的验证范围。
