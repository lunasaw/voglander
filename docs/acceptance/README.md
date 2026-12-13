# 验收记录

[文档总览](../README.md) · [专题架构](../architecture/README.md) · [压测与恢复](../benchmarks/README.md)

每份报告只说明对应候选和环境的结果。查找证据时先核对提交、测试数据和实际运行范围，再看未通过、未验证与复跑条件。

## 启动、设备与图像采集

| 场景 | 报告与操作说明 | 可核对的内容 |
| --- | --- | --- |
| 运行设置与集群 | [Mac 启动与双区域验收](mac-startup-cluster-20261208.md) | 启动诊断、业务开关、北京与上海节点 |
| GB28181 | [托管协议台本机验收](mac-managed-gb-lab-20261208.md) · [独立信令验证](../../deploy/single-site/tests/SIGNALING-INDEPENDENT.md) | 候选版本、模拟设备、信令和媒体边界 |
| 国标地图 | [设备地图与识别事件](../../doc/GB28181-MAP-ACCEPTANCE.md) | 坐标基准、位置上报、事件发生时的机位 |
| 图像采集 | [1.0.9 本地证据](../../doc/1.0.9/IMAGE-ASSET-COLLECTION-ACCEPTANCE.md) · [启动与图像采集候选](production-image-candidate-20261208.md) | 区分早期本地测试和后续候选的实测范围 |
| 共享区划 | [行政区划与实际产图](shared-administrative-regions-local-20261208.md) · [区划配置](../image-collection-regions.md) | 区划选择、设备绑定与历史任务快照 |

## ONVIF

- [设备管理、实验室与 SDK 0.1.0](onvif/README.md)附浏览器截图和[结构化结果](onvif/evidence/result-0.1.0.json)。区分独立 SDK 的能力和平台页面提供的操作。
- [发现凭据规则](onvif/credential-rules.md)与[国标操作对照](onvif/operation-gates.md)说明发现、纳管和操作前提。
- [已纳管机位的人形检测](onvif/person-detection.md)记录视觉任务使用 ONVIF 视频来源的条件。

## 视觉插件与天眼

以下为已有方案、夹具和阶段记录。天眼工作台与视觉任务的业务自动化暂缓，历史结果单独保留。

| 范围 | 资料 |
| --- | --- |
| 插件安装与校验 | [ARM64 静态制品校验](vision/plugin-intake-arm64.md) · [Conda 离线安装](vision/conda-arm64.md) |
| 推理与历史摘要 | [CPU 模型及四路合成媒体](vision/cpu-model-fixtures.md) · [Java 启动摘要验签原型](vision/historical-startup-java.md) |
| 天眼演练数据 | [固定样本](tianyan/fixed-fixture.md) · [合成事件生命周期](tianyan/event-lifecycle.md) · [区划目录接入](tianyan/region-catalogue.md) |
| 天眼负载 | [50 机位合成负载](tianyan/load-fixture.md) · [事件流容量](tianyan/feed-capacity.md) · [V11 阶段报告](../benchmarks/README.md#天眼-v11-合成演练) |
