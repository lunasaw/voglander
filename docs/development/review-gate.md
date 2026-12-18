# 第三阶段独立审查 · 统一入口与数据保护

审查对象为 [gate.py](../../scripts/governance/gate.py)、[Facts.java](../../scripts/governance/Facts.java)、[数据探针入口](../../scripts/governance/data/check.py) 和 [后端工作流](../../.github/workflows/backend-regression.yml)。审查人是编译后架构检查实施代理，独立于这些文件的实现者。审查基于本阶段未提交工作区，原版为 `75f4d6ee`。这里记录本地交叉审查，不能代替候选提交的独立 QA 或 GitHub 执行回执。

## 已复测的发现

在临时目录构造单文件 Java 输入，使用 JDK 17 调用 gate.source_scan。数据检查仅传入隔离 SQL 字符串，未在任何业务库执行。

|检查|初次观察|修复后复测|
|---|---|---|
|TEST-01|Demo.java 内的 JUnit 5 方法及 assertTrue((true))、assertEquals(1,1) 未报告|识别文件名一项、恒真断言两项|
|SPI-01|对自定义接口 CustomMediaProtocolHandler 做 instanceof 被语法扫描误判|相同输入不再报告。具体实现类型交由编译后继承检查|
|FLOW-01|开发者与 QA 名称只相差尾随空格仍通过|同一 SHA、同一输入被拒，提示需要独立 QA|
|DB-01|MySQL 版本化可执行注释中的 DROP TABLE 未命中，单引号目标名不同却得到相同计数器|可执行注释和普通 DROP 都得到一项，两个不同表名的计数器不再相同|
|CI 基准脚本|原版脚本预先导入候选的 focused 模块，门禁与 POM 可以混改|导入已推迟到选测阶段，工作流采用隔离模式执行基准脚本。模拟已有基线，检查器加 SQL、选测器加 POM、工作流加生产 Java 三组混改均被拒|

## 其他实测

- 将九个 POM 复制到临时目录，在 common 插入 web 编译依赖，gate.poms 抛出 ARC-01 并指出违规 POM 与目标模块。
- 从实际债务清单复制数据，在内存中调用 gate.compare。增加次数、同指纹更换成员、清退后恢复原条目均被拒，移除首条允许并返回清退记录。混改试验仅模拟 Git 返回已有清单，未提交或修改仓库历史。
- `python3 -I -B scripts/governance/gate.py guard --base HEAD` 在本阶段首次引入状态返回 0。该场景使用原提交和零生产改动约束，首次清单仍须人工核对。
- `python3 -B scripts/governance/data/check.py selftest` 返回 0，四个方法实跑，失败和跳过均为零。覆盖显式破坏性 DDL、打包资源、单引号及 MySQL 注释、Redis 探针标签作用域。

## 范围与风险

- 未在 GitHub 执行候选工作流。流程文件自身可被改写，仓库内脚本无法独立证明工作流未被移除。工作流、选测策略、Maven 配置和检查器单独变更需要受信任的评审，未修改分支保护。
- FLOW 核实字段和副本摘要，无法认证签字人身份、结果真伪或证明接口实际运行。静态 Java 语法规则无法穷举常量折叠、自定义断言或间接调用。
- SQL 分词只识别明确的破坏性语句，不证明动态 SQL、方言特性或迁移保留数据。SQLite 探针使用临时文件，独立发布模式才要求 V01 数据保留。在发布任务中必须显式启用该模式。MySQL、PostgreSQL 的实际版本升级与恢复仍需隔离环境证据。
