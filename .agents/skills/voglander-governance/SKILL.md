---
name: voglander-governance
description: Voglander 工程门禁执行、PR 基准核查、按 Issue 选测、Surefire XML 与验收回执对账。用于判断新增违规、测试是否真跑及候选能否放行。
---

# 选范围再执行

从根目录对照[门禁清单](../../../docs/development/gates.md)、[实施状态与记录格式](../../../docs/development/governance-execution.md)及[实际入口](../../../scripts/governance/gate.py)。先查 git rev-parse HEAD 和 git status --short -uall。工作区用 BASE=$(git rev-parse HEAD)，PR 在事件 head 检出上用 BASE=$(git merge-base "$TARGET_SHA" HEAD)，push 用事件 before。再查 git diff --name-status "$BASE" 与未跟踪文件。缺历史先核实，不拿 HEAD 代替 PR 基准。脏树单列差异，不把 HEAD 当已交验候选。首次安装仅接受入口 START 原点且生产不变，检查器和业务混改须分离，不改锚点。

核 python3 -V（3.10+）、java -version、javac -version、mvn -v 同用 JDK 17。按需核 redis-server、Docker 与隔离库，勿连接生产。删改类、切换版本或怀疑旧产物时用独立干净副本复建，核各模块 target/classes、实际资源及本轮 voglander-web/target 下扫描结果。保护已有报告。

命令统一前缀 `python3 -B scripts/governance/gate.py`，先核 --help。按影响选择，不逐行串跑。

|参数|范围|
|---|---|
|docs|根指令、开发、架构和 .agents/skills 链接。其他目录的转接文件另用入口 links 函数核对|
|guard --base "$BASE"|可信清单、防扩大及改动分离，不能证明实际调用|
|static --base "$BASE"|含 guard、文档、POM、AST、SQL，未验字节码|
|quick --base "$BASE"|非空全 md 仅守卫和链接，其他看入口后缀分支。生产 Java 会跑架构、API、按路径生命周期及打包核对|
|api --base "$BASE"|含前置检查、契约和探针、打包检查，不含架构 JUnit|
|full --base "$BASE"|跨层治理或校准，架构、API、生命周期选测，非全业务|
|baseline / cleared --base "$BASE"|前者只列清单，后者执行 full 级核验并比较清退|
|selftest|检查器变更或校准，Python 与 AST 夹具|
|templates、media、async、redis、lifecycle、locks、sqlite|查 BEHAVIOR 或 data/check.py 的方法集合。只在整组相关时单独跑。lifecycle-strict、locks-strict、release 检验目标行为，普通模式可能只复现旧缺陷。V01 未解除前阻断受影响旧库发布|

## TEST-01 与 FLOW-01

设备、媒体场景默认[复用 `vog-shared`](../voglander-development/references/e2e.md#公共环境)。分别记录公共依赖版本、被测后端实际 SHA、制品摘要和本轮场景证据。运行版本与候选不一致时，公共自检只能证明环境可用。按影响选测，不追加无关协议。

[国标直播快速重开](../voglander-development/references/e2e.md#国标停流和快速重开)按立即重开和延时对照分别记录执行次数、每次帧数和回收结果。区分公共脚本自检与专项回读，未测的时序、鉴权或状态项如实标注。延时对照不能代替立即重开。

交付前先按 PR 共同祖先跑 guard。首次安装和业务即使已有两个提交，合在一个 PR 仍可能触发 FLOW-01。先让目标分支实际包含已审安装提交，再重算共同祖先。不要替换 START 或用候选父提交代替真实基准。参见[生成治理摘要](../../../docs/development/governance-execution.md#生成治理摘要)。

每次用全新目录预登记，创建失败即停止采集。失败、跳过、空选、中止或目录碰撞隔离保存，核对原执行者、输入、开始时间和原始输出后再决定补跑范围。安全审查中止不重放被拒操作。下列 reports 和 evidence 均为 gate.py 子命令，签字和实际运行另行核实。

按[工作流 §5](../../../docs/development/workflow.md#5-阶段五验收门控)与[选测说明](../../../scripts/backend-regression/README.md)，小修先登记原失败、接口、状态和直接依赖。随修复维护 .github/backend-tests/<Issue号>.json，列精确 files、reason、tests（完整类#方法）、必要 counts 和 fixture。缺正例、拒绝、异常或回读就补。干净候选可预览 `python3 -B scripts/backend-regression/scope.py plan pull_request "$TARGET_SHA" "$(git rev-parse HEAD)"`。未映射项如 .agents 下文件核实实际分类，不冒充文档。按[测试指南](../../../docs/development/testing/README.md)在隔离环境以 -Dtest 指定方法，不因组名相关扩大到整组。保留必需 CI，ci --scope 由工作流调度，不手选范围绕过。

1. 开跑前记录 Unix 纳秒、候选、执行器和预期方法次数。逐环境核本轮独立 Surefire XML（Web target/surefire-reports）集合、参数次数和失败、错误、跳过。干净候选用 reports --record "$PRIVATE_SELECTION" 核 sha、startedNs、reports、tests 计数字典。空、额外、漏跑、旧报告、失败、跳过或依赖不可用都不放行。
2. 独立交接按[交付闭环](../voglander-development/references/delivery.md)，干净候选用 evidence --record "$PRIVATE_RECEIPT"。核开发与 QA 不同、sha 和 qaSha 都等于完整 HEAD、原始签字和场景摘要。元数据一致仍须回读实际结果。分列开发、独立 QA、远端 CI，缺回执写未验证。
3. 报告基准、候选或脏树、范围理由、命令与退出码、报告位置、预期/实跑/通过/失败/错误/跳过、状态回读、执行人和未测项。失败按指纹和 count 分新增、历史相同、扩大、减少或消失，核 exceptions 精确范围。review-candidates 和 architecture-review 单列人工复核，环境故障另列。给规则号、路径、类#方法、约束、实际影响、修法、[参考方法](../../../docs/development/references.md)、专项规范与本轮复现命令。禁止刷新基线、扩大例外或弱化断言。
