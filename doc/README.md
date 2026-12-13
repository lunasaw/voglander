# Voglander 版本档案

[文档总览](../docs/README.md) · [开发工作流](DEVELOPMENT_WORKFLOW.md) · [系统架构总览](architecture/current/ARCHITECTURE-OVERVIEW.md) · [项目经验与验收手册](PROJECT_EXPERIENCE.md) · [设备地图与识别事件验收](GB28181-MAP-ACCEPTANCE.md)

按版本号查阅当时的设计、实施和验收记录。排查当前行为时，请先核对目标分支和版本。方案描述预期行为，验收报告只覆盖报告中列出的环境和场景。

## 1.0.2 · SIP 网关接入

- [sip-gateway 1.8.0 接入方案](1.0.2/SIP-GATEWAY-INTEGRATION-PLAN.md)

## 1.0.3 · 架构与并发优化

- [架构快照](1.0.3/ARCHITECTURE.md) · [架构图](1.0.3/ARCHITECTURE.png) · [协议扩展](1.0.3/PROTOCOL-EXTENSIBILITY-DESIGN.md) · [高并发优化](1.0.3/OPTIMIZATION-DESIGN.md)
- [合并实施清单](1.0.3/MERGED-IMPLEMENTATION-CHECKLIST.md) · [Manager 与 Repository 测试计划](1.0.3/TDD-TEST-PLAN.md) · [实施报告](1.0.3/IMPLEMENTATION-REPORT.md) · [监控与告警](1.0.3/MONITORING.md)

## 1.0.4 · GB28181 注册与级联

- [级联下级方案](1.0.4/CASCADED-SUBORDINATE-PLAN.md) · [设备通道与网关集成](1.0.4/DEVICE-CHANNEL-GATEWAY-INTEGRATION.md)
- [注册链路端到端测试](1.0.4/E2E-REGISTRATION-TEST-PLAN.md) · [端到端测试方案模板](1.0.4/E2E-TEST-TEMPLATE.md)

## 1.0.5 · GB28181 可视化与联调

- [前后端技术方案](1.0.5/VISUALIZATION-TECH-PLAN.md) · [迭代任务分解](1.0.5/VISUALIZATION-SPRINT-PLAN.md) · [后端实施](1.0.5/VISUALIZATION-BACKEND-IMPL.md)
- [GB/T 28181-2022 协议测试计划](1.0.5/GB28181-2022-TDD-PLAN.md) · [缺陷修复与验收方案](1.0.5/VISUALIZATION-REMEDIATION-PLAN.md) · [验收报告](1.0.5/VISUALIZATION-ACCEPTANCE-REPORT.md)
- [真实联调前置条件与步骤](1.0.5/acceptance/README.md) · [直播验收脚本](1.0.5/acceptance/run-live-acceptance.sh)

## 1.0.6 · GB28181 协议验证台

- [验证台方案](1.0.6/GB28181-PROTOCOL-LAB-TECH-PLAN.md) · [前端实现](1.0.6/GB28181-PROTOCOL-LAB-FRONTEND-PLAN.md) · [界面截图](1.0.6/image.png)
- [模拟设备注册目标](1.0.6/GB28181-LAB-DEVICE-REGISTER-TARGET-PLAN.md) · [FFmpeg 模拟推流](1.0.6/GB28181-LAB-SIMULATED-PUSH-TECH-PLAN.md)

## 1.0.7 · 协议路由、设备管理与直播

- [架构快照](1.0.7/ARCHITECTURE.md) · [架构图](1.0.7/ARCHITECTURE.png) · [协议架构通用化](1.0.7/PROTOCOL-ARCHITECTURE-GENERICITY-PLAN.md)
- [平台设备管理](1.0.7/GB28181-DEVICE-MANAGEMENT-TECH-PLAN.md) · [目录、位置与告警订阅](1.0.7/GB28181-SUBSCRIPTION-TECH-PLAN.md)
- [INVITE 与 Call-ID 会话关联](1.0.7/GB28181-LIVE-INVITE-CALLID-SESSION-PLAN.md) · [直播缓存与媒体回调一致性](1.0.7/LIVE-STREAM-CACHE-CALLBACK-SYNC-TECH-PLAN.md)

## 1.0.8 · GB28181 级联客户端

- [下级平台客户端](1.0.8/GB28181-CASCADE-CLIENT-TECH-PLAN.md) · [级联 Web 层重构](1.0.8/CASCADE-WEB-LAYER-REFACTOR-PLAN.md)

## 1.0.9 · 业务长任务与图像采集

- [长任务引擎设计](1.0.9/DURABLE-BUSINESS-TASK-ENGINE-DETAILED-DESIGN.md) · [迁移前基线与回滚记录](1.0.9/DURABLE-BUSINESS-TASK-BASELINE.md) · [导出任务迁移](1.0.9/EXPORT-HANDLER-MIGRATION.md)
- [图像资产与采集详细设计](1.0.9/IMAGE-ASSET-COLLECTION-DETAILED-DESIGN.md) · [运维与回滚](1.0.9/IMAGE-ASSET-COLLECTION-OPERATIONS.md) · [本地验收及未验证项](1.0.9/IMAGE-ASSET-COLLECTION-ACCEPTANCE.md)

## 1.0.10 · 测试规范与审计

- [测试索引与提交前清单](1.0.10/README.md) · [分层测试规范](1.0.10/TESTING_SPECIFICATION.md) · [快速参考](1.0.10/TESTING_QUICK_REFERENCE.md) · [外部依赖过滤](1.0.10/EXTERNAL_DEPENDENCY_TESTING.md)
- [合规审计](1.0.10/TEST_COMPLIANCE_AUDIT_REPORT.md) · [修复与复核](1.0.10/TEST_COMPLIANCE_FIX_REPORT.md)

## 1.0.11 · 图像采集后端

- [缺口与实施计划](1.0.11/IMAGE-ASSET-COLLECTION-BACKEND-GAP-PLAN.md) · [后端技术设计](1.0.11/IMAGE-ASSET-COLLECTION-BACKEND-TECH-DESIGN.md)

## 1.10.0 · IPTV

- [iptv-org API 参考](1.10.0/IP-TV-API.md)
