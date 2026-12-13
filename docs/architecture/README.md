# 专题架构

[文档总览](../README.md) · [系统架构与时序图](../../doc/architecture/current/ARCHITECTURE-OVERVIEW.md) · [设计与实施计划](../superpowers/README.md)

## 业务设置、设备与级联

| 主题 | 设计和使用边界 | 相关记录 |
| --- | --- | --- |
| 业务设置 | [持久化开关与启动诊断](business-runtime-and-startup-analysis.md)，区分已配置、可用和不可用 | [启动与集群](../acceptance/mac-startup-cluster-20261208.md) |
| ONVIF | [网络设置与发现范围](onvif-network-business-settings.md) | [设备管理与实验室](../acceptance/onvif/README.md) |
| 区域媒体 | [节点选择、回退与会话租约](regional-media-workbench.md) | [区域调度](../benchmarks/regional-media-20261206/README.md) · [节点恢复](../benchmarks/regional-media-20261206/node-health.md) |
| 国标级联 | [1.0.8 下级平台设计](../../doc/1.0.8/GB28181-CASCADE-CLIENT-TECH-PLAN.md) | [录像控制与预览租约](../benchmarks/cascade-replay-20261206/README.md) |

**级联受管准入仍有设计前提。** 先看[节点启动代际的可信性缺口](../cascade/trusted-generation-gap.md)，再对照[受管会话证明草案](../cascade/managed-attempt-proof.md)和[早期实现分析](../cascade/trusted-generation-gap-analysis.md)。这些文件记录不同阶段的方案，不能据此判断某个部署已启用受管准入。

## 长任务、图像采集与区划

1. 从[业务长任务分层](../../doc/architecture/current/ARCHITECTURE-OVERVIEW.md#业务长任务内核分层)了解模块职责，任务创建、重试和补偿见[引擎详细设计](../../doc/1.0.9/DURABLE-BUSINESS-TASK-ENGINE-DETAILED-DESIGN.md)。
2. 查阅图像资产的[基础能力设计](../superpowers/specs/2026-07-14-voglander-image-asset-collection-design.md)、[1.0.9 详细设计](../../doc/1.0.9/IMAGE-ASSET-COLLECTION-DETAILED-DESIGN.md)及[运维与回滚](../../doc/1.0.9/IMAGE-ASSET-COLLECTION-OPERATIONS.md)。后续变更见 [1.0.11 缺口清单](../../doc/1.0.11/IMAGE-ASSET-COLLECTION-BACKEND-GAP-PLAN.md)与[后端方案](../../doc/1.0.11/IMAGE-ASSET-COLLECTION-BACKEND-TECH-DESIGN.md)。
3. 配置区域采集时，先核对[离线目录覆盖与替换](administrative-region-offline-seed.md)和[目录来源与授权](tianyan-region-catalog-provenance.md)，再查[通道绑定与历史快照](../image-collection-regions.md)及[规则保存和调度条件](image-collection-region-rules.md)。已保存规则能否产图，还取决于调度开关、权限和在线通道。

## 天眼与视觉插件

| 主题 | 阅读顺序 |
| --- | --- |
| 天眼 V11 | [交付目标](tianyan-v11-release-goal.md) → [产品化方案](tianyan-v11-productization.md) → [存储与地图查询](tianyan-v11-storage.md) → [实现评审](tianyan-v11-implementation-review.md) |
| 合成演练 | [契约说明](../contracts/tianyan/v1/README.md) · [OpenAPI](../contracts/tianyan/v1/openapi.json) · [SSE 事件结构](../contracts/tianyan/v1/feed.schema.json) · [广东合成样本](../contracts/tianyan/v1/fixtures/guangdong.synthetic.json) · [配对样本](../contracts/tianyan/v1/fixtures/paired-lab-v1.json) · [静态检查脚本](../contracts/tianyan/v1/check_contract.py) |
| Python 视觉插件 | [运行时计划](../superpowers/plans/2026-12-08-vision-python-plugin-runtime.md) → [P1 注册与发布](vision-plugin-registry-phase-1.md) → [P2 私有制品接收](vision-plugin-intake-p2.md) |

查阅[视觉插件与天眼阶段记录](../acceptance/README.md#视觉插件与天眼)时，请区分接口契约、合成演练和实际部署的验证范围。
