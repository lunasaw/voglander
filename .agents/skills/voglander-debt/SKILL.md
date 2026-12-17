---
name: voglander-debt
description: 按 Voglander 审计编号、规则、模块、类方法、指纹或批次定位历史技术债，复核证据并规划或验证精确清退。
---

# 先证明行为，再核清退

先按[当前进度](../../../docs/development/governance-execution.md#当前进度)查已确认边界，再读命中编号。查已清退项用原安装提交的两份 JSON 按 audit 精确筛选，当前 baseline 为空不能证明原判不存在。保留项继续计数。归档 eventMatches 及依赖按已定范围冻结，编解码先验证历史字节和拒绝行为，级联写入与转发分别决策。例外只按 exceptions.json 原成员及 recheck 复查。

从[审计表](../../../docs/development/audit-map.md)、[执行记录](../../../docs/development/governance-execution.md)、[字节码](../../../scripts/governance/architecture/debt.json)、[源码](../../../scripts/governance/source-debt.json)和[例外](../../../scripts/governance/exceptions.json)交叉查证。根目录例如：

```sh
python3 -B scripts/governance/gate.py baseline | rg -F 'OnvifRegistry' | rg -F '"batch": "B2"'
```

替换为 audit、rule、module、包名、class/owner、member、fingerprint 或 batch 的值，逐字段确认 file/path、target、count、retire/exit。审计与指纹非一一对应，空结果回查行为测试及原调用。按 P0 V01 SQLite 数据保护 → B1 核心正确性 → B2 持久化、Manager、缓存、事务 → B3 接口模型、序列化和质量推进。Q 只取证，E 按 reason 和 recheck 复审精确例外。

1. 在干净基准跑 full 留原扫描，按[影响分析](../voglander-development/references/impact.md)核真实调用、成熟替代和退出条件。固定业务正常、异常、拒绝和状态回读，涉及接口先后用[契约保护](../voglander-api-contract/SKILL.md)。仅分析时不改代码和清单。
2. 经工作流 Check 确认且获修复授权后按最小边界重构。复跑关联方法，查数据库、缓存、锁、提交与回滚。按[门禁](../voglander-governance/SKILL.md)比较本轮 source-scan.json 与 architecture-scan.json。先查失败阶段，若 AST 提前阻断，不能引用旧字节码结果。
3. 逐指纹比对旧新次数，移位、新增、扩大均单列，不净额抵消。仅在实测消失或减少且经复核获准后人工精删或调低对应 count，其他字段不动。分阶段阻断时每层复核后续跑。执行 `python3 -B scripts/governance/gate.py cleared --base "$BASE"` 核相对旧提交的清退与候选扫描完全一致，复查行为及新问题。更新审计、治理记录、候选和复核证据。删记录本身不能结案。
