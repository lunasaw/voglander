# 第三阶段工程门禁使用与验收

**V01 已通过第五阶段隔离复验，受影响的 SQLite 旧库尚未正式放行。** 普通检查退出 0 只能说明本次所选检查通过。发布前必须独立执行 `release`，保留退出状态、制品摘要、备份和恢复记录。仓库没有统一控制所有生产发布的入口，本次未更改分支保护或实际部署。

[第五阶段治理总账](#第五阶段治理总账) · [18 组规则](gates.md) · [历史判定](audit-map.md) · [按方法选择参考](references.md) · [架构记录](architecture-results.md) · [接口记录](api-results.md) · [数据和锁记录](data-results.md)

## 每日入口

仓库根目录使用 JDK 17、Maven 及 Python 3.10 以上。让 java、javac 与 Maven 使用同一 JDK。本机默认 JDK 27，本轮使用临时 Corretto 17、Maven 3.10.2、Python 3.11.15，不切换系统默认版本。命令中的基准应取 PR 共同祖先，推送用推送前的提交。不指定时默认 HEAD，包含工作区未跟踪文件。

```sh
BASE=$(git merge-base origin/dev HEAD)
python3 -B scripts/governance/gate.py quick --base "$BASE"
python3 -B scripts/governance/gate.py full --base "$BASE"
python3 -B scripts/governance/gate.py static --base "$BASE"
python3 -B scripts/governance/gate.py baseline
python3 -B scripts/governance/gate.py cleared --base "$BASE"
python3 -B scripts/governance/gate.py api --base "$BASE"
python3 -B scripts/governance/gate.py selftest
python3 -B scripts/governance/gate.py docs
```

- [统一入口](../../scripts/governance/gate.py) 的 quick 对纯文档只做清单保护和链接检查。生产 Java 变更扫描七模块，防止遗漏被依赖方。full 是架构、契约和生命周期选测，默认不跑全量业务回归。static 包括 POM、JDK 语法树、文档和 SQL，不能证明编译后行为。删改类后注意清理过期 target，推荐在干净副本复核。
- baseline 每行一个 JSON 对象。guard 对照 Git 旧清单检查是否扩大。cleared 执行与 full 同等的实测，要求当轮与项目清单精确一致，并列出相对基准的清退。selftest 运行 Python 校准及 AST 临时夹具，Java 反例由 full 选中的架构测试执行。
- 工作区实验首次安装以 `75f4d6ee1cac6efaf27f58b8322c581a771a88ba` 为原点，生产输入必须不变。首次引入没有可信旧脚本，依靠本轮独立复核。若此提交不再是 PR 共同祖先，先重新核对原版及生产差异，不能直接改锚点放行。
- [现有必需工作流](../../.github/workflows/backend-regression.yml) 保留 full 作业、原方法选测、七组聚合和 HTTP 回放。已有基准后先提取基准守卫与 API 差分器，用 Python 隔离模式执行。检查器和生产改动分开，基线清退和兼容登记可随业务变更提交。工作流本身仍须可信人工审查。未修改 GitHub 策略。
- [scope.py](../../scripts/backend-regression/scope.py) 只将明确列举的治理资产归入 policy。小修复继续提供 [Issue 选测清单](../../scripts/backend-regression/README.md)，不接受无关方法。full 路径复用 clean verify 的同轮 XML 和编译输出。focused 在原选测后单独调度治理方法，复用 Maven 增量编译。锁、SQLite 执行器按影响启用。独立选择 Backend regression 的 sqlite_release 输入将额外运行发布阻断。
- 失败先查看规则号、位置、目标和实际差异，查 [接口规范](api-rules.md)、[模块矩阵](../architecture/boundaries.md)、[数据规范](data-rules.md) 及下表。回退仅限单独评审的检查器修正，原必需检查和历史指纹不能删除或放宽。

## 生成治理摘要

在仓库根目录，仅对已核实候选、环境和命令的同轮 full 或 cleared 输出使用。BASE 指含清单的可信历史提交，SCAN 指该轮冻结输出目录。以下只读汇总不运行门禁，不从 target 自动挑选报告。先核验执行退出码、候选输入和 XML，再将摘要与原始回执一起归档。基准缺失、扫描中止或清单与扫描不符时，保留失败及差异，不能用上次的结果补齐。

```sh
python3 -B - "$BASE" "$SCAN" <<'PY'
import json, re, sys
from pathlib import Path
sys.path.insert(0, "scripts/governance")
import gate

base = gate.git("rev-parse", "--verify", "--end-of-options", sys.argv[1] + "^{commit}")
directory = Path(sys.argv[2])
files = (gate.SOURCE, gate.ARCH)
old = gate.index([row for p in files for row in json.loads(
    gate.git("show", f"{base}:{p}"), object_pairs_hook=gate.unique)])
source, arch = map(gate.read, files)
current = gate.index(source + arch)
ast = gate.read(directory / "source-scan.json")
asm = gate.read(directory / "architecture-scan.json")
scan = gate.index(ast + asm)
api = gate.read(directory / "api-contract.json")
runtime = gate.read(directory / "api-runtime.json")
rules = re.findall(r"^\|([A-Z]+-01)\|([^|]+)\|", Path("docs/development/gates.md").read_text(), re.M)
print("历史基准", base, "登记 HEAD", gate.git("rev-parse", "HEAD"))
print("规则组", len(rules), "标有静或增", [r for r, mode in rules if set(mode.split("·")[0]) & set("静增")])
print("例外", {k: len(v) for k, v in gate.read(gate.HERE / "exceptions.json").items()})
print("扫描指纹、次数", len(scan), sum(v["count"] for v in scan.values()))
print("新增、消失", len(scan.keys() - old.keys()), len(old.keys() - scan.keys()))
print("同指纹扩大", sum(scan[k]["count"] > old[k]["count"] for k in scan.keys() & old.keys()))
print("静态规模", {k: len(api[k]) for k in ("routes", "schemas", "errors")}, "运行观测", len(runtime))
gate.require(gate.index(ast) == gate.index(source), "源码扫描与登记不同，逐条复核")
metadata = {"audit", "batch", "owner", "reason", "retire"}
expected = [{k: v for k, v in row.items() if k not in metadata} for row in arch]
gate.require(gate.index(asm) == gate.index(expected), "字节码扫描与登记不同，逐条复核")
gate.compare(list(old.values()), list(current.values()))
PY
```

静、增是[设计分类](gates.md)，实际自动阻断和仅报告的子项查[实施矩阵](#规则实施状态)。消失项须排除移位，核对行为和授权后才计清退。运行观测数不等于通过路由数。用同一候选的 `gate.py reports --record` 核对选测，分列开发、独立 QA、正式 CI 的预期、实跑、通过、失败、错误、跳过和原始证据。按[当前进度](#当前进度)补待决项、已批差异、未测项和责任人，不能从指纹数推断。版本交付另列数据保护、恢复、受影响的锁与媒体严格检查、真实回放和回滚点。

## 第六阶段接管

2026-12-15 复核时，首次安装提交 `90ab8c36` 后的业务提交为 `40081fb9b8cabc896064e51449ab2959c533dfc5`。最终 close5-full 清单 SHA-256 为 `5c4455fca377124086e81a418bd751a3470073be402269b44b07ad318410bd51`，相对首次安装 246 条变动全部匹配。此前 q41c-full 仅三份文档不同。以下各阶段的 Git 状态和失败记录按当时输入理解。

- 保留 4 条归档依赖、21 条历史编解码和 6 条级联判断。按 fingerprint 和 count 对照原清单。三项审阅例外与一项测试桥接例外另计。原有历史清退项不得重新登记。
- V41 中止的扩展试验不计通过。V52 证据目录冲突的采集作废，核实原件及新目录的复跑记录。签名历史正例核对文件系统能力，保留 macOS 失败和 Linux 同源复验，不能跨平台代签。
- 首次安装须在未改生产的原点独立审查。业务 PR 的共同祖先应已含获审门禁，按实际目标重算。核当前远端规则、候选 SHA、工单、正式验收和工作流结果。新提交、合并、部署和发布分别按授权执行。

## 规则实施状态

本节保留第三阶段交接结果。最新进度见[第五阶段治理总账](#第五阶段治理总账)。

每行仅对列出的子项声明状态。命令为 `python3 -B scripts/governance/gate.py` 的子命令。涉及业务语义的验证必须在同候选运行和独立审查。

|组|实际状态及执行方式|仍需验证或审查|
|---|---|---|
|API-01|自动阻断，api 核 420 路由、226 结构、权限和错误声明及 12 项观测。ADD 与 EXTEND 允许兼容登记|84 个动态响应、第三方动态入口、完整授权链、文件及媒体字节、真实历史输入和写后状态|
|ARC-01|自动及增量阻断，full 对照九模块直接边、测试和聚合范围、字节码方向、源文件编译覆盖|动态加载、反射及外部 SPI 回调语义，POM 解析未展开完整 effective model|
|SVC-01|增量阻断，full 检查领域层持久化成员和调用|跨域状态归属、复杂度和编排位置|
|SPI-01|增量阻断，设备 ID 特定 ONVIF 前缀与具体媒体处理器判断。media 选测协议建立与终止|注册唯一性、标识可信来源、其他前缀及绕路，需核重复注册拒绝|
|MEDIA-01|行为验证，media、redis、lifecycle 对首播、停止、回读、删除失败和状态冲突选测|V07/V08 严格模式失败。V12 缓存写入中断补偿与 V13 在线批删仍为疑似，未联真实 ZLM|
|ASYNC-01|自动阻断原调度分类，async 测 FIFO、关闭与取消。裸线程、线程池和中断仅报告|资源退出、迟到回调、线程所有权、重试总时限与 V42 需进一步故障注入|
|ORM-01|增量阻断，full 检查实际 JDBC、Mapper、IService、DO、隐式 Wrapper 与非仓储 SQL 执行|动态 DDL、间接 SQL、数据库谓词含义，不能仅凭注入认定执行|
|DB-01|自动阻断新增显式破坏性 SQL、打包差异，sqlite 重放，release 独立失败|V01 未修复。其他方言升级、隐式提交和生产恢复演练未验证|
|MGR-01|增量阻断递归 DO 与 Wrapper 签名。templates 验证 CRUD，redis 验证事务及缓存。模板调用仅报告|专用业务方法必要性、双键清理和并发回填|
|LOCK-01|增量阻断无令牌释放，locks 核真实 Redis，locks-strict 失败|V04/V05 未修复，集群分区、长租期与全部锁入口未验证|
|TX-01|行为验证，redis 实测混合写入回滚和提交。lifecycle-strict 捕获 V06。空谓词候选仅报告|跨表不变量、事务代理和外部 I/O 顺序须按业务路径取证|
|WEB-01|增量阻断，full 核映射签名和持久化调用，允许装配后直接调用 Manager|原始 Object 的运行值、Req/VO 语义及授权拒绝须回放|
|MODEL-01|增量阻断，full 核额外 Jackson、Gson 和明确废弃转换，api 比较结构和部分字节|FastJSON2 自定义编解码、时间与枚举实际格式、V29 正常摘要未全验|
|ERR-01|增量阻断直接回传通用异常消息，api 核 68 项业务枚举及 AjaxResult 码组和异常映射|拼接、间接泄漏、日志脱敏、V20 实际唯一约束分类|
|CFG-01|自动阻断实验推流开关偏离，lifecycle 用独立 Spring 容器验证缺省、开启、关闭、非法值与重复启动|多配置来源优先级、实验库隔离、启动外连和全环境副作用|
|TEST-01|自动及增量阻断，新增 Java 测试路径、命名、JUnit 4 导入、部分恒真断言与真实选测 XML 对账|复杂等价表达式、弱断言和捕获异常后假通过仍需审查。聚合覆盖率不证明具体方法|
|CODE-01|自动阻断包根及规范相对链接。项目废弃方法调用、跨方法相同大段实现仅报告|角色命名、平行职责、外部消费方和退役证据仍需人工判断|
|FLOW-01|guard 校验版本及分离变更，evidence 核 SHA、开发与 QA 分离和 Apifox 双份摘要|签字身份、Check、独立验收和发布授权必须人工读回，不自动代签|

## 历史台账与例外

首次安装时，[编译后清单](../../scripts/governance/architecture/debt.json) 226 个指纹、235 次命中，[语法树清单](../../scripts/governance/source-debt.json) 13 个指纹、13 次命中。合计 **239 个指纹、248 次命中**，表示命中位置与次数，不等价于缺陷数。行号不入指纹。JDK 语法树的标准打印及 ASM 规范化指令、描述符、类名、相对路径和目标共同区分位置。相同指纹按数量比较，移动不能抵扣，减少也要求同步清退。

1. 在干净基准运行 full，查看当前分支差异。输出位于 voglander-web/target 的 source-scan.json、architecture-scan.json、api-contract.json 及 api-runtime.json。只可人工删除已消失的违规条目或调低对应 count，保留其余字段。复跑 cleared 与受影响行为测试。旧项重新引入会超过新基准。
2. 新发现项先保存候选与证据。review-candidates.json 列出 AST 报告，architecture-review.json 列出废弃及模板调用位置。首次安装报告含 59 个线程与中断观察、51 个既有非标准测试文件中的方法、16 项废弃调用和 87 项模板审查信号。相同方法体仅报告至少 8 句、标准打印不少于 300 字符的重复。报告不授予豁免。未见有效筛选的可疑调用需补 SQL 或真实 Wrapper 证据。
3. 初次新增项 P3-01 至 P3-04 见[编译后复核](architecture-results.md)。另核实 P3-S1 级联路由和通道校验六处设备前缀分支，P3-S2 ControllerExceptionLogAspect 一处直接返回运行时异常消息，P3-S3 DeviceManagerLivenessTest 一处恒真断言。这里仅列首次安装的直接结构事实。V21、V24、V33 的原位置沿用原号。历史治理保留旧调用者语义并按 B3 清退。
4. [例外表](../../scripts/governance/exceptions.json) 记录 V59/V60/V61 与 P3-E1 测试桥的精确包声明。桥接包用于访问 Spring 包级 API。仅允许已登记声明，不豁免类中调用。例外和运行摘要不允许普通业务修改，独立治理需先评审变更理由和边界。不得用自动刷新扩大基线。
5. API 以外部形状比较，新增兼容项按[登记步骤](api-results.md)连同生成清单提交。旧版检查器仍比原基准，删除路径、字段、变类型、认证或默认值等不能靠同步替换快照消失。遇到真正的对外变更需单列旧值、新值、影响和明确决策。

## 证据与复核

- reports --record 私有路径 在干净候选核 sha、startedNs（本次运行前采集的 Unix 纳秒）、reports（独立 XML 目录）及 tests（完整类名#方法名到正整数次数）。外部记录须来自可信执行器。CI 原选测仍拒绝已有目录，逐方法经 [focused.verify](../../scripts/backend-regression/focused.py) 核对。当轮治理方法删除对应旧报告，核新报告时间和用例，禁止将其他测试实跑数字补入。
- evidence --record 私有路径 要求 sha、qaSha 均为当前完整 HEAD，developer 与 qa 不同，checkRecord、qaRecord、scope、executor 非空，result 为 passed，apiAffected 为布尔。涉及 API 时 scenarios 逐项包含 project、branch、endpoint、case、scenario、version、frontend、backend、sha256。两个相对路径从记录目录解析，必须是独立文件且原字节摘要相等。私有记录不入仓。真实接口 JSON 仅由 Apifox 维护。
- 交叉审查见[入口与数据](review-gate.md)、[API](review-api.md)、[字节码](review-boundary.md)。本轮针对未提交工作区，无新的候选提交、远端 CI、外部独立 QA 回执或部署批准。未推送、创建 PR 或部署。

## 实测记录

本节保留第三阶段交接结果。最新进度见[第五阶段治理总账](#第五阶段治理总账)。

下表记录本地各独立命令。使用测试依赖 ASM Tree 9.6 和 JDK 编译器树 API，避免额外构建 ArchUnit 类型图。所有计数按方法或脚本场景分别核对，重复运行不累计。工作区与独立副本的 api-contract.json、api-runtime.json、architecture-scan.json 和 source-scan.json 分别逐字节一致。YAML 加载、步骤 Bash 语法、git diff --check 通过。

|命令尾部或执行方式|观察与退出码|
|---|---|
|full|0。17/17，0 跳过。含原有架构 5、边界 5、API 3、生命周期 4。原始干净检出叠加门禁后 Maven 38.820 秒，缓存复跑一次 12.643 秒。86 份 SQL 与 28 个打包资源核对|
|selftest|0。入口 6、数据 4、API 11、既有选测与新增策略测试 28，共 49 个。覆盖空扫描、损坏语法、空选、漏跑、跳过、旧报告、计数、身份与摘要、文件名、重复及格式变化|
|media 与 async 同一次选测|0。9 个媒体与删除场景、3 个 FIFO 与取消场景，全部通过，0 跳过|
|templates|0。DeviceManager 嵌套套件 8 个方法实跑，含正常、重复、缺参、空结果、更新、删除及分页。临时 SQLite|
|redis|0。Docker 隔离 Redis 与临时 SQLite，8/8，0 跳过。首播与停止、目录混合事务失败回滚和提交、锁时机、缓存回读。需要 Docker 和本机空闲 6379 端口|
|lifecycle-strict|1。4 个方法中 3 个失败，0 跳过。V06 仅 id 的输入到达无有效条件的查询。V07 远端删除返回空仍报告成功或写离线。V08 节点缺失仍返回更新成功。实验开关矩阵通过|
|sqlite 与 release|分别 0 和 1。4/4 与 3/4，0 跳过。V01 缺哨兵导致临时用户 2→1、设备 1→0，恢复后逐行一致|
|locks 与 locks-strict|分别 0 和 1。4/4 与 2/4，0 跳过。V04 未获取仍释放，V05 在提交与回滚前已可被竞争者取得。需要 redis-server 在 PATH|
|ci --scope full --base HEAD|本地模拟治理步骤退出 0，复用前述 17 项干净副本报告与启动时间，核策略并补跑隔离数据库与锁诊断。未执行 GitHub 托管作业、全量业务测试或全部原有 HTTP 回放|

生命周期诊断使用[真实业务入口](../../voglander-web/src/test/java/io/github/lunasaw/voglander/governance/LifecycleEvidenceTest.java)，V06 在存储调用前截取真实 Wrapper，未执行危险删除。V07/V08 在远端、节点及 Manager 边界注入结果，不能推断真实设备或生产数据库状态。严格模式失败是原始缺陷证据，日常诊断成功只说明能观测。V01 独立阻断不会因其他诊断成功解除。

## 第三阶段交接时的安排

- 项目 Skill 优先实现影响范围与选测提示、基线差异解释、Apifox 双副本校验和证据归档。调用现有入口并展示具体 XML 与失败指纹，禁止自动改清单、补造签字或批准发布。
- P0 单独治理 V01，先补缺表保留、备份恢复和方言证据。B1 按 V02–V11 的正常与故障路径回读，锁和危险删除以严格模式为退出条件。B2 逐域下沉持久化，先冻结查询、事务和缓存行为。B3 逐端点核外部消费者及原始报文字节。Q 保留疑似判断直到可复现或证伪，E 按例外事件复审。
- 业务重构开工前记录候选与基准 SHA、依赖版本、消费者、受影响路由与状态、同版脱敏场景、隔离环境、回滚条件和负责人。缺少同版输入、目标环境实测或审批时明确阻塞该项，不能以静态清单充作运行成功。

## 第五阶段治理总账

### 当前进度

2026-12-14 用户已确认五项 Check。按输入清单独立提交原 80 条治理变动，分支 `codex/phase5-governance`，本地提交 `90ab8c365e30b49b8edeb3a640f81282d0dc8d90`。Git 默认检测到改名，按 --no-renames 复核为 80 条。本轮菜单链接、总账和生产修复均在该提交之外。干净克隆上的 full 通过 17/17，作为本地治理起点。没有推送或创建 PR。远端仍缺含门禁的生产比较基准。

V01–V03 的第二版通过独立本地验收，开发与验收各为 55/55、严格 4/4。[隔离测试、制品和恢复记录](data-results.md#第五阶段-sqlite-修复验证)另列。正式发布仍阻断。V06–V08 的兼容边界已按推荐方案批准，执行中不再为相同差异重复申请。B1 审批仅限后文 V06–V08 的三个差异。V20 的独立决定限 B3 生效。V47 的双参数 Java 重载和后续 MySQL 单列映射已分别获批。第五阶段“已完成”指本地实现及对应验证完成。原有审计和门禁实测节保留修复前结果，发布、远端 CI 和正式 PR 验收单独核定。

#### 2026-12-15 本地组合

[逐项状态](#逐项复核与接续)列出 61 项原判的当前去向。以首次安装提交为比较基准，冻结组合 q41c-full 的清单摘要为 `156c329cb083d6d981ee1f1c7bf0ec73622a8955b8a075aceb934f6a1309a2b3`。246 条变动路径包括 132 条生产 Java、99 条测试 Java 及 15 条其他路径，含删除及未跟踪文件。组合 full 17/17。后续仅修订交付记录、证据定位和批次口径。

|实施轮次|累计变动路径|本轮清退指纹 / 命中|剩余指纹 / 命中|复核重点|
|---|---:|---:|---:|---|
|首次安装|原资产 80|0 / 0|239 / 248|干净副本，生产目录和 SQL 未动|
|P0 含 V02、V03|21|0 / 0|239 / 248|旧库拒启、增量、回滚、健康备份恢复|
|B1|53|11 / 19|228 / 229|令牌锁、事务、媒体动作与回读|
|B2 含 ONVIF|181|167 / 168|61 / 61|持久化归位、三库、缓存与兼容边界|
|B3、Q、E 及交错返修|246|30 / 30|31 / 31|Web 模型、错误、协议、分片、设备归属、延迟失效及目录|

- 逐轮对照无新增、移位或计数扩大。字节码 226/235 → 25/25，源码 13/13 → 6/6，共清退 208 条、217 次。按原归属余 B2 六条、B3 二十五条。21 条 MODEL-01 涉及严格解析及历史字节，4 条 ORM-01 按决定保留归档依赖，6 条 SPI-01 涉及仍待决定的级联行为。均保留原指纹和次数。另有 60 项线程及中断提示、51 项历史测试提示、91 项模板复核信号，不抵扣违规。
- 契约的 420 条路由、226 个结构、69 组错误及 12 个运行校准场景未变。13 处 Java 签名记录变化分属设备 4、媒体节点 4、区域规则 5。两个复核信号为 VisionPluginEventCore 与 GlobalExceptionHandler。完整契约文件有差异。已批准的行为变化和未覆盖的输入见各轮记录。现有 Apifox 元数据不能证明同版业务样例回放。
- [打包与恢复](data-results.md#第五阶段组合制品复核)使用相同生产文件。隔离严格检查 4/4。以新 Web 包内嵌仓储直接复验七组拒启和恢复。未改工作流、检查器、契约快照、豁免、线上配置或分支保护。未执行正式发布。
- 尚待决定的十处差异为级联写入与转发各一项、V32 的 Java 异常、V42 信令时序、V25 重建识别、V12 就绪发布、V13 拉流删除、N02 创建输入、N01 同值排序及 SQLite 时间回显。均保留旧行为。V25 的同步规则已确认，两版仍会误写同号重建的新记录，新增内部标识及三库迁移尚未获批。
- 第六阶段优先按各项决定复用已复现的三库、回环及故障场景。编解码更换须独立核对旧字节、拒绝语义及下游消费。门禁交接应将真实 Issue、候选 SHA、独立验收与同版脱敏样例关联。首次安装保护仍要求远端先具备可信比较基准。

### 5.2 B1 本地验收与清退

基准为本地首次安装提交。沿用 P0 的 16 个文件和 V02、V03 验收。另冻结 31 个 B1 文件，组成 5 组互不重叠的输入。清单、选择登记、XML、运行日志和独立回执在本地私有目录 phase5-b1。各组有方法重叠，不累加。对外兼容只使用已批准的三项变化，原值与新值见本页后文。

|范围|原始故障与候选结果|独立核验及边界|
|---|---|---|
|V11 集成依赖|默认缺 Redis 或 PostgreSQL 各跳 1，选测拒绝。强制缺依赖各失败 1，符合负例预期。隔离服务可用时强制 Redis 7/7、PostgreSQL 1/1。full 17/17|另一个克隆实测 Redis 默认缺服务、强制缺服务、强制可用，核开发侧全矩阵原始 XML。依赖缺失未计为通过|
|V04、V05|8 个入口及异常和接替共 10 个红例，用户角色另有 3 个红例。实际注入的 StringRedisTemplate 测试替身补令牌读回与条件删除。26/26，隔离 Redis 的 locks-strict 4/4。保留 5 秒等待、30 秒租期|另一个克隆重复 26/26、严格 4/4。ASM 与 javap 逐成员核对。仅代码叠加的完整门禁曾在历史文档行号处停止，补直接 ASM 审核，再用含文档的组合候选跑 cleared。无续租，未证明超过租期仍持续互斥|
|V06–V08|条件删除 3 个红例、启停 11 个红例。修复后 28/28，lifecycle-strict 4/4。23 个额外 MockMvc 场景实际经过业务服务和 MyBatis，逐项回读 SQLite。原探针的“成功”对照缺标记，本次补明确 true、false、无标记及失败|独立 28/28、严格 4/4，另 17 个 MockMvc 场景。使用 SDK 1.0.12 和回环夹具核实响应解析。实体 ZLM 诊断需登录，未证明运行中代理的真实远端销毁或缺失。未验证完整 JWT 与线上消费者|
|V09、V10|取消扫描后父状态改变，旧实现仍取消子记录。任务选测 10/10，另核取消矩阵 8/8。三库实际 Mapper 验证过期 0/0、两行取消、运行中阻止终态、完成 1、重放 0/0、闰日边界及 100 条上限。SIP 两项受控竞争红例，修复后 18/18|独立合并 33/33，核源码、字节码和三库开发证据。扫描后完成通过确定性事务交错验证。未模拟多库集群或真实 SIP 终端|

组合清退前 full 为 16/17，唯一失败项要求删除下列旧登记。原 13/13 源码指纹逐字节一致。ASM 从 226/235 降至 215/216，其他行逐字段一致。合计 239/248 → 228/229，B1 已无历史指纹。新增、扩大、移位均 0。经独立复核与授权，只删除下列 11 行。组合 cleared 17/17，420 条路由、226 个结构、69 组错误和 12 个运行探针与干净基准逐字节一致。未改检查器、快照或例外。

|审计与规则|原始指纹|旧 → 新|修改位置与关联验证|
|---|---|---|---|
|V04 · LOCK-01|09cac8e875d9ad030172c282611a590b7891d9e0e3206ed5d560f32d6aaf6825|2 → 0|MenuManager#deleteMenuInternal，ManagerLockOwnershipTest、locks-strict|
|V09 · ORM-01|10c64290b8fe524a610114bd9b3c79be64639d0284b0aec1f4c37367608a6884|1 → 0|BusinessTaskCancellationReconciler#reconcile，BusinessTaskCancellationReconcilerTest、三库 Mapper|
|V09 · ORM-01|12a13c961e4070cb33d316ac689f155a630b7fff96c2cef121ea2deca01822e0|1 → 0|BusinessTaskCancellationReconciler#reconcile，BusinessTaskCancellationReconcilerTest、三库 Mapper|
|V04 · LOCK-01|348df939b1053a58058810868d4227f149fcc1c8c49a07fc737c175f6825e711|2 → 0|RoleManager#roleInternal，ManagerLockOwnershipTest、locks-strict|
|V04 · LOCK-01|388c0f1a42555dc2a1cb589462707a53dba93cc25f824d3b0b98cb24c8572860|2 → 0|DeptManager#deptInternal，ManagerLockOwnershipTest、locks-strict|
|V04 · LOCK-01|7c441ca798e2c1c4036a47a196c4cef5abf737fd1481dee64edb4fc4bbc55360|2 → 0|DeviceChannelManager#deviceChannelInternal，ManagerLockOwnershipTest、locks-strict|
|V04 · LOCK-01|9279a87459afa3a3f8aedae9219a5acd51c0c677c48034c24f7b85bc2b38bb29|2 → 0|RoleManager#deleteRoleInternal，ManagerLockOwnershipTest、locks-strict|
|V04 · LOCK-01|943842d6f2097992f0d483d9ff8c1f5f940d84100cbd7a8d84a2fac2bc91f603|2 → 0|MenuManager#menuInternal，ManagerLockOwnershipTest、locks-strict|
|V04 · LOCK-01|99cc8f8be9e291e4251980b87a07cfdfcd99ba0a1c937f825558d2ee771b6b09|2 → 0|DeviceChannelManager#deleteDeviceChannelInternal，ManagerLockOwnershipTest、locks-strict|
|V09 · ORM-01|bd487379c9d49313efcdba3f8258ecc21203e321bfba7125217335fb30370e0b|1 → 0|BusinessTaskCancellationReconciler#run，BusinessTaskCancellationReconcilerTest、三库 Mapper|
|V04 · LOCK-01|fa8af99b8667d4d60e25ad842c5b011b3cd63cef037febca84d8512796bcb951|2 → 0|DeptManager#deleteDeptInternal，ManagerLockOwnershipTest、locks-strict|

### 5.3 B2 本地进度

**V19** 的 Web 层保留 Camera、历史示例、校验和错误映射。登记与资产的识别、写入及事务由 [OnvifDeviceManager](../../voglander-manager/src/main/java/io/github/lunasaw/voglander/manager/manager/OnvifDeviceManager.java) 管理。Repository 的专用 Store 维护固定值绑定、更新行数与旧库信任表探测。以登记关系和协议类型关联资产，保留原 ID 生成方式。提交后由 DeviceManager 失效设备主键和编号。回滚不清缓存。首版在已有登记缺失资产时仍读到缓存旧值，独立验收拒绝。第二版提交后只用对应编号和协议的已缓存 DTO 补取待失效主键。主键读取本身不填缓存，测试中独立预热该键。

- 开发与独立选测各 17/17，另验隔离 Redis 双键、回滚、示例及同编号异协议设备。三方言实测含真实登记、设备及信任表 DDL，设备缓存参数由替身观察。保留旧库无信任表、仅相似表名和跨表回滚。未连接真实 ONVIF 终端。
- 两版真实 Controller 的 21 条基础响应、含实际 JwtAuthInterceptor 和身份服务替身的 27 条响应分别对照。仅替换生成 UUID 后响应逐字节一致。含列表读、401、403 和拒绝前后无写。两轮均有 6/8 份库投影原始字节不同，仅为原 Map.of 生成的 extend 子字段顺序，解析该 JSON 列后 8/8 等价。保留原始差异，未改存储格式。无正式 Apifox 样例回放。
- 相对 B1，单项 ASM 215/216 → 203/204。仅下列 12 条消失，无新增、移位或扩大。二版经独立复核，清退后 cleared 17/17，含源码在内合计 216/217。结构与运行探针同基准。逐项均关联 OnvifRegistryCacheTest、OnvifRegistryDeleteTest 和新旧 HTTP 比对。
- **V20 授权限 B3**。POST /api/v1/onvif/devices、PUT /api/v1/onvif/devices/{id} 的非重复约束故障当前都返回 HTTP 409、code 409 和“该媒体节点已添加此设备”。已批准改为 HTTP 500、code 500 和“无法完成 ONVIF 操作”，客户端将按系统错误处理。真实重复和缺资产仍为原来的各自 409，失败均回滚。B2 未提前切换。

|审计与规则|指纹|旧 → 新|原 OnvifRegistry 方法|
|---|---|---|---|
|V19 · ORM-01|048349f36705c03c32730636dc8f43b9bc396cad786f47c3d0c246c243714bcc|1 → 0|save|
|V19 · ORM-01|0919e8e40aeeb311c77e56312ea4e60053a814bc6b3955c5635a175959563cae|1 → 0|withStartupHistory|
|V19 · ORM-01|2a7452235e910dcd4ffcfc6fcd68682003523956d81febda711d185e7e0a8c22|1 → 0|delete|
|V19 · ORM-01|44873bec32b87ba5d1446bb2de1b0420a1301ddc1352114390024a43ea03dda6|1 → 0|hasTrustTable|
|V19 · ORM-01|58917be22f4c0b74f9135847367606a0e57dc16ce21700db952d5eedfa77344e|1 → 0|save|
|V19 · ORM-01|6a7d9a6724a42ff06d24f19a0dbf2d31c7aa1ea7617fd835ce8dd08d01dfc77e|1 → 0|get|
|V19 · ORM-01|7353b2e65add52035a0830b9dd8b12ab61ce8937d5fb110e4b0e81121740f07e|1 → 0|save|
|V19 · ORM-01|80fbd052643a8097a291a95673ffd2952f065e138142c0e557dff77fc19d3622|1 → 0|list|
|V19 · ORM-01|9ef4554ab66cbba92ab3e98c3d884f199aa42bd48bb684da56fde82e940e8f79|1 → 0|delete|
|V19 · ORM-01|a6be12121cab031b3498dfc26827681aaa3c0098ab6ed31148f2f4e1dfe4e597|1 → 0|find|
|V19 · ORM-01|b393f992c02137aa1554b9c5d9b121610b0145111b2bcc224ac0fcd8516680cf|1 → 0|delete|
|V19 · ORM-01|cab2c8dfad6f3d8d330f20e4baf53e7094d9f54d4b0a68fef2e9995e4270db39|1 → 0|save|

**V53** 将网络设置的单行读取、首次创建和按修订号更新交给 [Repository](../../voglander-repository/src/main/java/io/github/lunasaw/voglander/repository/onvif/OnvifNetworkSettingsStore.java)。由 [Manager](../../voglander-manager/src/main/java/io/github/lunasaw/voglander/manager/manager/OnvifNetworkSettingsManager.java) 区分版本冲突和存储失败。Web 仍负责部署上限、管理员权限及 HTTP 映射。固定行的条件写入是并发竞争的判据，未另加缓存或跨语句事务。

- 开发选测 11/11，独立复跑 12/12，覆盖 OnvifNetworkRevisionTest、OnvifNetworkSettingsControllerTest、OnvifNetworkSettingsTest、OnvifNetworkTest 和 OnvifPresenceTest。MockMvc 验证管理员访问、拒绝、空网段、修订号、时间和 400、403、409、503。未验证完整过滤链。
- 两轮均在临时 SQLite、PostgreSQL 16、MySQL 8 验证首次创建和同版更新各只成功一次，旧版本不改原值。重建实例和连接后核对单行内容及毫秒时间，无完整服务重启。保留首次写失败后如已有行则按冲突返回的原行为。
- 独立扫描只减少下列 Web Store 的三条 ORM-01。相对 V19，ASM 203/204 → 200/201。清退后 cleared 17/17，合计 213/214。源码指纹和两份 API 输出与干净基准逐字节一致，无新增、扩大或移位。

|审计与规则|指纹|旧 → 新|原 OnvifNetworkSettingsStore 方法|
|---|---|---|---|
|V53 · ORM-01|50d16e5f640e0ff2d4c6718264f3be52f0644201a7fe405068dad9c51f08e13a|1 → 0|read|
|V53 · ORM-01|b8f88fbc077051f0147ebafc131f540a28f8c9da06a7742f87dd1ddf23c7d5a1|1 → 0|save|
|V53 · ORM-01|be7d466bd8a46ab01e57245e1883ad923214fc177f32bae1d9261b8269b8a29c|1 → 0|save|

**V18、V49 锁所有权和中断** 原始业务键的两个 process 重载沿用业务键、序列化与 7200 秒租期。复用 RedisLockUtil 生成的独立令牌，仅持有者在事务完成后释放。RedisLockUtils 的公开签名、正常写入值和 60 秒租期不变。未发现使用该工具的仓内生产调用方。

- 二版热态取消后仍写入，四版首次连接中断向外抛错。五版在项目 3 秒命令超时和 4.2 秒服务器暂停下，3 次中断均在超时后写入，后继争抢失败。六版 Lettuce 路径按同一键取 Redis 时间，扣除取时的往返耗时，在写入脚本中先判截止时间。只有确认获取后才做令牌条件释放。
- 开发及独立选测各 35/35，locks-strict 各 4/4，包含 LegacyLockOwnershipTest、ManagerLockOwnershipTest 和 UserRoleTransactionTest。独立冷、热 12 次中断，两个超时档位、两个暂停时点共 20 例。16 次中断返回 false 并保留标志，4 次无中断保留超时异常。已有同值键保留，16 个空键的后继都能立即获取。Redis 7.2.11 另验取时后暂停 5 例，均未迟到写入。
- 没有单列指纹。增加一次取时往返，需支持 EVAL 和 TIME。未验证已写入后应答丢失、租期过长的事务、时钟跳变、主从切换和其他驱动。

**V47 目标定位复现** 在两个临时 SQLite 代理上调用 PushProxyBizServiceImpl 的双参数重载，真实 Mapper 回读 7 种组合。仅给 ID 2 时写到第 1 行。给 ID 1、DTO 给 ID 2 时写到第 2 行，参数为 99 仍返回 true。没有调用媒体节点或 ZLM。两个现有 HTTP 更新入口直接经 Manager，仓内只搜到该重载的声明与实现。外部 Java 消费者未知，未把该故障归为已验证的 HTTP 行为。

**V47 兼容性决定** 用户已单独批准仅调整 updatePushProxyWithRecreation(Long id, PushProxyDTO updateDTO)。DTO 不带 ID 或 ID 一致时按参数 ID 定位。两个 ID 冲突抛 IllegalArgumentException，目标不存在时沿用更新失败的 ServiceException，均不写入。依赖原错误成功值的 Java 调用方需要处理拒绝。单参数重载、现有 HTTP 路由和启停结果约定不变。

**V16 和 V14 的两个媒体节点方法** 原 DTO 读在同类内调用标有缓存注解的方法，两次均查库。改由 [MediaNodeServiceImpl](../../voglander-manager/src/main/java/io/github/lunasaw/voglander/manager/service/impl/MediaNodeServiceImpl.java) 代理读取，并在 [MediaNodeManager](../../voglander-manager/src/main/java/io/github/lunasaw/voglander/manager/manager/MediaNodeManager.java) 对外保留两个 DTO 入口，原 DO 读取改为内部方法。值类型、主键、unique:serverId 和 TTL 不变。事务内直读，提交后清理主键、新旧编号及延迟队列，回滚保留。单键清理失败仍调度并处理其他键。

- 独立复核二版发现改名停用后，阻塞中的旧查询越过两次失效，旧编号仍可读取启用节点 3599 秒。最终候选在 500 ms 窗口外放弃回填，写入完成过晚则清理对应键。缓存命中返回独立 DTO。两处仅供手工上下文注册的测试配置取消了全应用扫描，避免替换其他用例的缓存区域。
- 开发选测 49 次含 48 个不同方法，独立 48/48。包含 MediaNodeDtoCacheTest、MediaNodeManagerTest 的嵌套 Cache、MediaNodeConditionalDeletionTest、MediaNodeFlagIntegrationTest 和 ONVIF 回归。按门禁的选定类方式核对两份嵌套报告，内层 1/1，外层容器 0 个，均留存。
- 独立 SQLite 与 Redis 探针复验正常及阻塞时序。读超时后两个控制器方法均回查，数据库超时保留且不重试。主键清理超时后，三个键均已入队、驱逐并可消费，旧名为空，主键和新名均为停用。冷启动若超过窗口，首次读取可能不留缓存。原探针在并行时两次未满足预热前提，串行原样复跑及显式预热均通过。未验证长时故障导致立即清理和排队同时失败或多节点时钟偏移。
- 与 V49 联合复核共 87 个不同方法通过。仅下列两个 MGR-01 消失，V14 仍有 19 个。ASM 200/201 → 198/199，源码 13/13，合计 211/212。无新增、移位或扩大。清退后 cleared 17/17，源码与两份 API 输出同干净基准。

|审计与规则|指纹|旧 → 新|原类和方法|
|---|---|---|---|
|V14 · MGR-01|5840928b7f723d63b210cd2094bc778e86ee6ac4a207ac7f51000915254f499a|1 → 0|MediaNodeManager#getById|
|V14 · MGR-01|af8e1b9b86c1c329134bc4112c6ff0baa823dfa6390bd93ecf9465249e71de67|1 → 0|MediaNodeManager#getByServerId|

**V26 与 V45 版本条件更新** 原两处固定 SQL 分别由 [区域绑定仓储](../../voglander-repository/src/main/java/io/github/lunasaw/voglander/repository/image/ImageCollectionRegionBindingStore.java) 和 [站点设置仓储](../../voglander-repository/src/main/java/io/github/lunasaw/voglander/repository/runtime/RuntimeSettingsStore.java) 维护。业务调用经 ImageCollectionRegionBindingManager 和 RuntimeSettingsManager，保留原子更新谓词、绑定值、行数判断和时间精度。未引入缓存、迁移、启动开关或新事务。

- V26 的 ImageCollectionRegionRevisionTest 等 9 项通过。首次选测中两个带 Path 参数的 XML 方法名无法通过原校验器，改为每个测试实例注入临时目录后原校验器通过。独立 9/9，另验 ImageCollectionRegionalFlowIntegrationTest 2/2，隔离开关可核实的第二轮计入，回滚后修订号 0、设备行数 0。验证权限、目录身份、历史任务、清空不恢复旧绑定和重建读取。
- V45 的 RuntimeSettingsRevisionTest、ProtocolLabRuntimeSettingsTest 及视觉插件入口等开发、独立各 9/9。两个开关分别验证授权、默认、禁用、历史配置和持久化。SQLite 首次插入争用原来由驱动抛出未分类异常，入口映射为 503。沿用该行为，陈旧版本仍为 409。PostgreSQL 和 MySQL 的首次重复写仍返回空结果。
- 两项均用临时 SQLite、PostgreSQL 16 和 MySQL 8 执行开发及独立并发探针。首次和同版本竞争分别仅有一个赢家，拒绝后回读原状态。重建实例和连接，不含完整进程重启、全部认证链或 Apifox 字节回放。
- 单独相对 V53 核实下列五条 ORM-01，其他行逐字段一致。合并已验 V16 与 V49 后 ASM 193/194，源码 13/13，总计 206/207。98 个变动路径的组合 cleared 17/17，API 结构、运行探针和源码扫描与干净基准同字节，无新增、扩大或移位。

|审计与规则|指纹|旧 → 新|原类和方法|
|---|---|---|---|
|V45 · ORM-01|038541e489033cefbb9ef32d8259e46ecfb8c54371ef576d44b93bca0885f1fb|1 → 0|RuntimeSettingsStore#compareAndSet|
|V45 · ORM-01|1a44f1e633ed66a1ad85bf2f2ac547a26669c9ed9d7b78013ffb95fbf4980db5|1 → 0|RuntimeSettingsStore#compareAndSet|
|V26 · ORM-01|5cd55828e174177e977068108684a71a6d0b1a148e0e6d826a5dfc3f11ff81dc|1 → 0|ImageCollectionRegionBindingStore#current|
|V26 · ORM-01|c8f744b55d6f688235fd7f6cfa75b6137abc310f21eacd401f0e1012cc9c0c9c|1 → 0|ImageCollectionRegionBindingStore#replace|
|V45 · ORM-01|f57639b430bc720db1d8904efadf880ae75ac7f3403118b9677a3b6d07c12f41|1 → 0|RuntimeSettingsStore#read|

**V39 与 V55 信任替换和离线示例** V39 的 OnvifCredentialBook 沿用原有校验、密文处理、授权和响应。OnvifCredentialManager 管理信任替换事务，[规则仓储](../../voglander-repository/src/main/java/io/github/lunasaw/voglander/repository/onvif/OnvifCredentialStore.java) 负责读写。旧版直接调用替换时，第二写失败会丢失原记录。原有 confirm 外层事务已能回滚，候选保留该路径并补齐直接调用的事务。旧密文、空输入保留原值、删除、缺表和外层回滚均已对照。未改规则编辑先读后写的并发窗口。

- 规则重复在 SQLite 沿用原 500，PostgreSQL 与 MySQL 沿用 409。PostgreSQL 同一相机并发替换可能发生唯一键冲突，原版和候选在相同时序下保留一条完整记录。V20 决策仅针对 B3 设备新增及编辑，不适用于此处。
- V55 原四路初始化曾触发 SQLite 锁升级冲突。StartupOfflineDeviceInitializer 在原开关为真且收到 Ready 事件后调用 StartupOfflineDeviceManager。[示例仓储](../../voglander-repository/src/main/java/io/github/lunasaw/voglander/repository/bootstrap/StartupOfflineDeviceStore.java) 使用原表和键。先在事务内竞争唯一标记，再写该阶段数据。保留库存和位置分阶段提交，已开启外层事务时加入。标记失败回滚后核对结果，业务写失败继续上抛。
- 开发与独立复验分别为 OnvifCredentialPersistenceTest 等 11/11、StartupOfflineDeviceInitializerTest 等 16/16，均无跳过。隔离 SQLite、PostgreSQL 16、MySQL 8 实测竞争、两类回滚、删除重启、旧位置和历史示例。核对损坏的 SQLite 库拒启前后字节、登记失败不留库存、位置失败时已提交库存仍在。未接真实设备或完整部署。
- 108 个变动路径中只新增以下 16 条清退。与上一候选逐字段对照，ASM 177/178，源码 13/13，合计 190/191。API 结构与 12 项校准产物同字节，cleared 17/17。没有新增、扩大或移动。

|审计与规则|指纹|旧 → 新|原类和方法|
|---|---|---|---|
|V55 · ORM-01|072d6feac2848dbd29e31f5d233970a34f936f9791505294a6c417dba84f1d7a|1 → 0|StartupOfflineDeviceInitializer#addOnvif|
|V55 · ORM-01|16b1bf77388c6dfffce1774caa6212473e846a2adb3ed7689a9d355244d3ec66|1 → 0|StartupOfflineDeviceInitializer#addUpstreamPlatform|
|V39 · ORM-01|1b4eb546aa39386a2a0d677bd3a51ad8365a96247aebc8e2917086069e8f16a3|1 → 0|OnvifCredentialBook#trust|
|V55 · ORM-01|32faf5cf5560cf1ce839b7d8845bda167fa9ba3e7087ad6fa68e030c0d824f4f|1 → 0|StartupOfflineDeviceInitializer#addPosition|
|V39 · ORM-01|37a5b6de8c750debfb2c4c080a92f7cfe98e068b792c48cac4fc3ef1deca80c5|1 → 0|OnvifCredentialBook#trust|
|V39 · ORM-01|415b0b1f810d43a8feecddab3e56115e5a4ba20800dadf5c5977e91e4dae2199|1 → 0|OnvifCredentialBook#stored|
|V39 · ORM-01|47e096eb90d7e364f503c96100fa5041745d76c004cbc0b04441ceec09b2ec86|1 → 0|OnvifCredentialBook#save|
|V39 · ORM-01|6a99baee8c9c1bcd669ff6efcdd931b7e16c7af83df413d7e5514755ee1a5796|1 → 0|OnvifCredentialBook#save|
|V55 · ORM-01|73f34f4df01489334a4743eee26c4f042e9176187de544e9d7a94a2c1c05d74b|1 → 0|StartupOfflineDeviceInitializer#addGb|
|V55 · ORM-01|7adbbe76f8d79f06f7e0b813aa96dc63a2cf3fc519031c14d5b50e2c2c49aceb|1 → 0|StartupOfflineDeviceInitializer#lambda$seedOnce$2|
|V39 · ORM-01|7fb83e92091bb4c43496b367eb90ebfe577adb3a8403d93a979ef55e55bdb3d8|1 → 0|OnvifCredentialBook#delete|
|V55 · ORM-01|83ed49ac53883ecf223299b4d3f538a8a7ba8849c18499f9a24f3ec81962b671|1 → 0|StartupOfflineDeviceInitializer#count|
|V39 · ORM-01|856a943ac1615a2658bfdcbeb80eb4e44680885ba3ecab02d45d9b67b67b66d0|1 → 0|OnvifCredentialBook#trust|
|V39 · ORM-01|a541b384b20d660770f5c964a3f49b3b26410b4279fc5fe9f469afe986031ae6|1 → 0|OnvifCredentialBook#rules|
|V55 · ORM-01|dac249c5520a6acb7cc290b77f12396a8a02d5075b2c21bb0161209978d98354|1 → 0|StartupOfflineDeviceInitializer#insertDevice|
|V55 · ORM-01|eb3dc0277d6d0c64fc9d82a7557e718a708bd1008058c8460ac2d47480982215|1 → 0|StartupOfflineDeviceInitializer#addPosition|

**V15 和 V14 用户读取** UserManager 的 getUserByUsername、getUserMenus 返回既有业务 DTO。原先 getUserList 分页对每位用户执行两条角色 SQL。现在每 100 个用户分别读取关联和有效角色，超过该数量再分块。保留逐用户等值条件，使用参数化 UNION ALL。弃用初版 IN 查询，其在 PostgreSQL 和 MySQL 实测出现顺序差异。原查询没有显式排序，其他执行计划仍可能改变次序。

- UserPageRolesTest 等开发和独立各 13/13，隔离三库另各 3/3。原 50 行 102 条语句，候选 1 行和 50 行均 4 条，1001 行 24 条。关联包含停用、缺失和重复角色，有效角色单独过滤。验证历史重复、空页、菜单权限与匿名拒绝，角色更新事务提交后四键失效，回滚时保留缓存和旧角色。
- 三库同输入各 10 组 MockMvc 响应摘要均一致。MySQL 注销自动更新时间导致动态数据一组不一致，保留差异，统一隔离数据中该列的值后复核，令牌仍无效。未覆盖完整 HTTP 鉴权过滤链及所有并发计划。

|审计与规则|指纹|旧 → 新|原类和方法|
|---|---|---|---|
|V14 · MGR-01|63ba2b40a3b138872805c23693c8e8a78511521789e68f00e57d0e062924961d|1 → 0|UserManager#getUserByUsername|
|V14 · MGR-01|ed7583a359f77d0a5c64fd47fdb1ae04936699a64163da0b2fb28924b7dfb125|1 → 0|UserManager#getUserMenus|

**V36 与 P3-03 拉流** StreamProxyManager 使用显式查询条件，批量删除共用预览谓词。旧内部空更新会修改首条记录，候选发出 SQL 前拒绝。两个公开更新入口缺 ID 仍返回 HTTP 200、业务码 500 和“代理ID不能为空”。StreamProxyBizServiceImpl 经 Manager 翻页，保留启用、空节点、计数和 ID 顺序。102 行跨页执行 106 条 SELECT。V13 另按 Q 验证。

- StreamProxySqlTest、StreamProxyScheduledSyncTest 等开发与独立各 18/18。独立 SQLite、PostgreSQL 16、MySQL 8 与 Redis 补验旧 27、新 30 个场景，共同场景回读一致。未连接真实 ZLM。独立复验发现旧版和首版候选在外层事务回滚后均有 Redis 延迟失效任务留存，数据库行已恢复。缓存补测和修复单独登记。
- 上述两个领域的 117 路径组合经独立复核，清退 2 条 MGR-01、4 条 ORM-01、10 条 SVC-01。ASM 161/162 和源码 13/13，累计剩余 174/175。其余记录逐字段一致，无新增、扩大或移位。API 结构和运行校准结果与干净基准同字节，cleared 17/17。

|审计与规则|指纹|旧 → 新|原类和方法|
|---|---|---|---|
|P3-03 · SVC-01|011ad4ac4fc0b4a50246f5ba9e6794ab81b7381830a5b5f9543dda4b6f31c655|1 → 0|StreamProxyBizServiceImpl#syncAllEnabledStreamProxyStatus|
|P3-03 · SVC-01|1072fa6475f7c5a5873a70ab09e459ab1f0ba84c704ed57639d4421a7592836e|1 → 0|StreamProxyBizServiceImpl#syncAllEnabledStreamProxyStatus|
|P3-03 · SVC-01|456f7fc39f13f5d76c15050f8fba7855c393d6cd0f61cb702ce40987245f5339|1 → 0|StreamProxyBizServiceImpl#syncAllEnabledStreamProxyStatus|
|P3-03 · SVC-01|51407461512853553b422c72151f843a7f31a58be497fa1435600b6efa906150|1 → 0|StreamProxyBizServiceImpl#syncAllEnabledStreamProxyStatus|
|P3-03 · SVC-01|8594245c3a2a593d4d97e0d416c53875e034517b3d3fcc6e650fb4267f511f95|1 → 0|StreamProxyBizServiceImpl#syncAllEnabledStreamProxyStatus|
|V36 · ORM-01|8ac84162452c4b8c065f1f1380feaebf17b1c5833a749b833655319267ab4495|1 → 0|StreamProxyManager#getPage|
|P3-03 · SVC-01|b519b21940f160dbf87c07a5b40f76ad2a47c635240d0e7588acb29df6abaefd|1 → 0|StreamProxyBizServiceImpl#syncAllEnabledStreamProxyStatus|
|V36 · ORM-01|b57b3ea6858f30e937540c1cdfb3005d739563d4533757ff09a11443712b259c|1 → 0|StreamProxyManager#get|
|V36 · ORM-01|bbd64554804e8f3ff5640e7b57bf24f5e2899afa8673cbfc4b73beab951ec97b|1 → 0|StreamProxyManager#update|
|P3-03 · SVC-01|bebb7f72caaf39628c0a3c077b95f827c9f32fa1aad3b7d4e052b1d344fb6c86|1 → 0|StreamProxyBizServiceImpl#syncAllEnabledStreamProxyStatus|
|V36 · ORM-01|e128abc0d54acd9d0db65532d9a67b401dea6f1bd6674bf75d5fb55af3189095|1 → 0|StreamProxyManager#deleteBatch|
|P3-03 · SVC-01|ec342f423dd8d224855a3ffd27ee4e8a46b67c3fc34622f5130d8c7ae5662d68|1 → 0|StreamProxyBizServiceImpl#syncAllEnabledStreamProxyStatus|
|P3-03 · SVC-01|edd1903f4cff2527772e4a16cfb96954305d45562d736775aa4275e319d34872|1 → 0|StreamProxyBizServiceImpl#syncAllEnabledStreamProxyStatus|
|P3-03 · SVC-01|f921f023e49fb296c76b4fecf1f53e45fed98987dd43885919339e2baec86d75|1 → 0|StreamProxyBizServiceImpl#streamProxyService:Lio/github/lunasaw/voglander/manager/service/StreamProxyService;|

**V23 和 V27 位置查询** [DevicePositionQueryStore](../../voglander-repository/src/main/java/io/github/lunasaw/voglander/repository/device/DevicePositionQueryStore.java) 保留三套固定查询和 JDBC 投影。[DevicePositionQueryManager](../../voglander-manager/src/main/java/io/github/lunasaw/voglander/manager/manager/DevicePositionQueryManager.java) 分开处理地图接收时间和视觉双时间条件。Web 保留鉴权、区域、示例历史和 VO。协议类型及登记联查仍按原条件执行，未改 V21。示例时间经时间戳转换，真实点沿用驱动文本。

- DeviceMapControllerTest、DeviceMapHttpStatusTest 和 OnvifPersonEventTest 等开发和独立分别实跑 12 个方法共 15 次，零失败、错误或跳过。首次开发外层脚本按默认次数统计，参数化方法数量检查失败。按事前登记的每个方法两次，用原校验器核验，并由独立副本核对 6 个实际调用。
- SQLite、MySQL 8、PostgreSQL 16 对照旧版验证 501 行上限、同一时点较大 ID、缺位置、历史与真实点、迟到和超前报告、12 组坐标边界。独立 MockMvc 在 UTC 和 Asia/Shanghai 分别对照 14 组 HTTP 状态、缓存头和响应摘要，未见漂移。历史升级和权限链使用 SQLite，未接地图供应商或真实设备。
- 124 路径组合扫描与上一版只差以下三条 ORM-01。另叠加拉流缓存补单后四个扫描产物仍逐字节一致。ASM 158/159，源码 13/13，剩余 171/172，cleared 17/17，无新增、扩大或移位。

|审计与规则|指纹|旧 → 新|原类和方法|
|---|---|---|---|
|V27 · ORM-01|6497af2e8cffee78467fcb1915aa9bf5a5cfdb2fcdf32f1b7f21f54b69f5ab83|1 → 0|LoopbackVisionTaskInput#positionAt|
|V23 · ORM-01|8b2fc8fbce2922266fa8fc803ec5bd302037fbac87e9bf2f3e5bf20c63bd568a|1 → 0|DeviceMapController#at|
|V23 · ORM-01|d3779d8849e78c765409ed8862deaa0765d6f90142dd16480ee7bb4b2ae6b5f7|1 → 0|DeviceMapController#overview|

**V36 事务与缓存补验** 旧版及首版在外层回滚后数据库已恢复，但更新场景有三个缓存键被清除并入队，两行批删涉及四键。StreamProxyManager 复用 Spring 提交回调及 DelayedCacheEviction。无事务仍在写成功后处理，事务内在提交后分别清理主键和旧新业务键，每个键独立重试。

- 新增 6 个方法中旧版 5 个失败。最终 StreamProxySqlTest 等开发、独立各 24/24。三库使用同一事务数据源和实际 Redis，独立另测 12 场，含回滚时无任务、同键去重、单键故障及延迟消费。提交后重放陈旧值，650 ms 后显式执行 drainDue，旧新业务键和主键失效，旁路键保留。未覆盖保存点、进程在提交后回调前崩溃、整体 Redis 故障或真实 ZLM。
- 与地图合并前后两版的区别只有 Manager 和关联测试。没有额外清退。124 路径 full 17/17，剩余仍为 171/172。

**V47 目标更新及 MySQL 共享映射** PushProxyBizServiceImpl 的双参数重载先核对两个 ID，再调用已有 PushProxyManager.updateById。单参数和 HTTP 调用路径不改。旧版 10 项专测有 6 项失败。候选 PushProxyUpdateTargetTest 10/10，另验 PushProxyLifecycleResultTest 5/5。SQLite、PostgreSQL 按 ID 2 更新只改第二行，ID 冲突先抛 IllegalArgumentException，缺失目标沿用 ServiceException 的业务码 600005 和“业务异常”，拒绝后无写入或失效。125 个路径的 full 17/17，不包含下述方言兼容性证明。

- 原共享 Mapper 在 MySQL 8.0.46 上生成未引用的 schema 列名，SELECT 和直接 UPDATE 均返回 SQLState 42000、错误号 1064。隔离 MockMvc 对 POST /api/v1/push-proxy/get 和 PUT /api/v1/push-proxy/update 的有效请求均返回 HTTP 200、业务码 600207、“推流代理操作失败”。临时样本仅对该 MySQL 列使用反引号后返回 HTTP 200、业务码 0、“操作成功”，更新实际生效。SQLite 和 PostgreSQL 对照成功。
- 共享列映射还涉及增删、分页和启停路径。该兼容性变化独立于 V47 的双参数重载批准，临时样本单独留档。

**V17 区域调度的持久化边界** [RegionalMediaRepository](../../voglander-repository/src/main/java/io/github/lunasaw/voglander/repository/cluster/RegionalMediaRepository.java) 承担固定 SQL、行映射和条件更新。[SQLite 区域迁移](../../voglander-repository/src/main/java/io/github/lunasaw/voglander/repository/config/SqliteRegionalMediaSchemaMigrator.java) 接续原初始化依赖。RegionalMediaStore 负责策略、租约、锁定顺序、事务和审计，先更新 epoch，再读原策略及核对版本。保留原始表、索引和 1.0.13 历史脚本，未改部署配置。回滚恢复原类即可按原结构读写。

- 开发候选 41 个方法，严格 SQLite 4 个，三库和编码探针 16 个。验证基础初始化开关、缺表保护、前后双向读写、并发只能一方提交、审计第二写故障和租约失败恢复。早期带临时目录参数的 XML 名称与默认方法名不符，改为实例字段并重跑。测试上下文初版按具体类获取接口代理失败，修正装配后重跑。原始开发副本缺少前序文档更新，其 full 未通过。以按当前文档和完整前序候选重新构造的总控扫描为准。
- 独立复验 41 + 4 + 16 均通过。另加 2 项隔离补测。7 种启动顺序均在拒启前后保持整库字节。旧版与候选交替写入后三库均回读到版本 3、审计 3 条和租约 2 条，20 对 HTTP 输出的状态、业务码及字节摘要一致。未验证客户真实数据和网络鉴权链。
- 历史正文缺 regionTags、显式空值、未知字段、重复键、空正文、非法枚举、大整数、严格与宽松 ObjectMapper 都有差分记录。直接换 FastJSON2 的默认输出缺空字段，未知字段拒绝也有区别。保留 encode 和 decode 原位置与原调用，两个旧 MODEL-01 没有清退，也未新增例外。仅替换编码库不能证明兼容。
- 19 个 ORM-01 均由 1 降为 0。ASM 139/140，源码 13/13，总计 152/153，其他行逐字段不变。API 结构与运行校准没有漂移，cleared 17/17。

|审计与规则|指纹|旧 → 新|原类和方法|
|---|---|---|---|
|V17 · ORM-01|251bbde46501492ec754e6f649bc12ea91eeedcd4bcfcdf77053b61ecaa1a366|1 → 0|RegionalMediaStore#migrateSqlite|
|V17 · ORM-01|3f752d3e9163581eda784d77ee42811d99fe9f8045a93dfe254dd0fc25cffe52|1 → 0|RegionalMediaStore#clearStalePending|
|V17 · ORM-01|4629c2108a5769148c9cea25716b6d917de5a2531a2652da30a4413d634e52a0|1 → 0|RegionalMediaStore#claim|
|V17 · ORM-01|47e4184c31a36ee0583147b9552e0a76efd07131786f62b341615694e1c6a0d8|1 → 0|RegionalMediaStore#read|
|V17 · ORM-01|4a2ef6ad0812949b7aa322bbb801a30adc6a0e441b00b5c5f4ebbb79f2cb428b|1 → 0|RegionalMediaStore#releaseAbsentManualPreview|
|V17 · ORM-01|59f1acc1d3bfc8174c9fd80732911c3ced4a4fe5f04c7059a81213b0a80a010c|1 → 0|RegionalMediaStore#replaceRegionTags|
|V17 · ORM-01|5bcaad94152f564496b1fabe1f6b5a1df0cf11529372444b106b19ab527c39c5|1 → 0|RegionalMediaStore#migrateSqlite|
|V17 · ORM-01|6085da716259c414afcf21aa640ed03c6f5f33b3f74346c51ee1734cdd312cdd|1 → 0|RegionalMediaStore#migrateSqlite|
|V17 · ORM-01|60f2770b9943179caf93f4a0251d89d0e78b7ad6a31b47d77da452f2adab4b68|1 → 0|RegionalMediaStore#manualPreviewsBefore|
|V17 · ORM-01|62a6d8c67918fbc87cf9f663c7cf340429d0bad4c556d97a2416e3707b8069b6|1 → 0|RegionalMediaStore#allocations|
|V17 · ORM-01|7e41bbb7c7840ff56134ea1a1bde8d4b411d8fe9520cbd61733fbdf4190c2900|1 → 0|RegionalMediaStore#counts|
|V17 · ORM-01|8c85c6ad887498c8f275b000bf9ed2856f3c48f362cb1df90085ed626be21a16|1 → 0|RegionalMediaStore#migrateSqlite|
|V17 · ORM-01|971cf0b5985c6cad1379a5e0d3d1315062e4a1c570e7a8467aed3e11c1aad065|1 → 0|RegionalMediaStore#release|
|V17 · ORM-01|aeff92f5c11072133b74960fcd3b57e08465f6fae933d117c1a81ec6594c1593|1 → 0|RegionalMediaStore#persist|
|V17 · ORM-01|c2a75bbbec733f5e4aec9f175832730381534468f2872cace7cb99d58851bd08|1 → 0|RegionalMediaStore#persist|
|V17 · ORM-01|c8ed7912849b5008bad6719d46646e7161fa3b26595ac2ecb0ba50af7d7602d8|1 → 0|RegionalMediaStore#activate|
|V17 · ORM-01|eeaf00b3aaeedcb0f9ecfd79d3d99e19d1d386bdbf43b70d4e99137f9b46eaca|1 → 0|RegionalMediaStore#audit|
|V17 · ORM-01|f41384e6b401defad369b2f886fe417884a44f21d119ef37e270fc1605df4d4f|1 → 0|RegionalMediaStore#lockAdmission|
|V17 · ORM-01|fb91398f2bb65fdb09117f7d14db6042ada08b4621173e394e53516e87813877|1 → 0|RegionalMediaStore#migrateSqlite|

**V47 独立复验** 原版 7 组双行库误写对照可复现。候选 15 个方法全部通过，独立运行三库探针各 18 项。SQLite 和 PostgreSQL 分别 18/18。MySQL 8.0.46 的 ID 冲突和两种空参数在发 SQL 前拒绝，另 15 项在查询中报 1064。探针核对实际参数 2 和 99，均无误写，无法证明 MySQL 正常写入。独立原版和候选 HTTP 的有效读写都返回 HTTP 200、业务码 600207。开发临时转义实验的 16 项通过不能作为正式候选的 MySQL 通过证据。

**V40、V54 和 P3-03 用户管理** 插件上传和版本管理保留 Web 的权限、开关、文件与签名校验。票据及版本操作分别进入 VisionPluginIntakeManager 和 VisionPluginVersionManager。Repository 按站点限定槽位、请求、版本和修订，冲突后回读。沿用单句提交，没有把文件操作与数据库写入放进同一事务。过期不释放配额，接收失败仅在文件清理完成后补偿仍为 RECEIVING 的票据。原有状态已变但文件丢失的竞争风险仍在。

- V40 开发选测 13/13，V54 为 16/16。三库探针分别 12/12、9/9，旧版与候选一致，包含抢最后一个槽、站点隔离、接受条件冲突、版本重放、排序截断和失败回读。未接真实外部验证器或模拟断电。
- 系统初始化和用户管理按顺序叠加，UserManager 负责用户和角色的写事务。初始化保留旧账户启停状态、自定义资料和原有零行处理。角色写保留提交流程和四类缓存失效。控制器不再持有三个持久化 Service，已有 UserService 的调用仍可用。复核 MGR-01 人工提示四处，包括初始化插入和更新、创建和更新用户。初始化保留特殊校验，普通写沿用原字段范围和角色更新语义。没有新增缓存、锁和例外。
- 开发先测初始化 6/6，叠加后 24/24 含初始化。三库每库 1、50、1001 人分页为 4、4、24 条 SQL。固定合成数据的更新时间，30 对 HTTP 状态、业务码和响应字节相同。未覆盖完整生产过滤链、真实账户或并发启动。
- 插件验收独立编译原版、V40、组合版，每版 30 个方法共 33 次通过，三库各阶段均通过 21 个场景。独立补测 15 对顺序与补偿结果相同。固定同一张票据后上传 9 对、版本登记拒绝 4 对响应字节一致。删除文件失败时仍保留配额，写入结果丢失时按请求键先回读。
- 用户组独立验收两版各 31 项通过，分别为初始化 9 和权限入口 22。初次准备历史行漏填非空列，各 3 项错误，保留失败记录并更正测试数据后重跑。三库验证回滚后四键保留、提交后四键清除、两种结束方式均释放锁。真实 HTTP 回放角色写入 401、403、授权恢复，并核拒绝时三张表无变化。三库重放的 30 对摘要相同。
- 合并前 ASM 为 139/140，单独扫描分别只消失 11 和 33 条。合并后 95/96，加源码 13/13 共 108/109。其余内容逐项相同。清退前 17 项中仅编译边界因历史记录已消失失败，清退后 cleared 17/17。接口结构和运行校准与安装时相同。两组均未改表、迁移及部署配置，按各组清单恢复生产类及对应调用方即可回退。

|审计与规则|指纹|旧 → 新|原类和方法|
|---|---|---|---|
|V40 · ORM-01|03e9db11ee270f7e9fa2ad7ddcd787edfa3206c7ada90ee11e4b2d9a8ad483ff|1 → 0|VisionPluginIntake#stage|
|V54 · ORM-01|156da2dab47e103f4f31dfc586057e2e9ec1d46c8305b5c6d92f23a9e7609a54|1 → 0|VisionPluginStore#find|
|V40 · ORM-01|166e95d0a79975a5f7fb223ac3c2e7b6217ca8597f1fe9515bd6db0c5301f60c|1 → 0|VisionPluginIntake#accept|
|V40 · ORM-01|2fd57a3bd7ac4cef63ef4096dcc0c218576b66d284abd65f6b87b9e6a60fd441|1 → 0|VisionPluginIntake#reserve|
|V40 · ORM-01|55b383bb3de3e2d568feaf4f4a99a984506e588ac19b8564b2a3693b0187c72d|1 → 0|VisionPluginIntake#reserve|
|V54 · ORM-01|851b2cdada86847d975a54363fbef390efa07e3d3d1608e803152a200a934481|1 → 0|VisionPluginStore#list|
|V40 · ORM-01|ac266df86b032e9a30bf82e5502cd985b11426623ac13b2505cfa56ad03e14a7|1 → 0|VisionPluginIntake#byTicket|
|V54 · ORM-01|b52b58077985be7ee8b12ae3a026cf9b4b9f80a35f0e486545409c800f53800a|1 → 0|VisionPluginStore#insert|
|V40 · ORM-01|b74c8096d35e37ffb7ce74b61c8ad7188621b953deaac17e90bee1816d716d22|1 → 0|VisionPluginIntake#abort|
|V54 · ORM-01|ba36da5763e1620be2745e251733f6ceadd380f7a9a6375726caea68d75b450d|1 → 0|VisionPluginStore#byRequest|
|V54 · ORM-01|ffe3acb7bdf07e07cdc53ad616568c20456eb91bba5cfac1e345f3a732513572|1 → 0|VisionPluginStore#transition|
|P3-03 · ORM-01|01fea81ca0ac9df61b0eb58d332f656f86558648bfd0ef390d5dca4e0c263215|1 → 0|UserInitializer#initDefaultAdmin|
|P3-03 · ORM-01|13cfa322343452cbaf4cdd19148673ff3a848016efb08660f83c4da372847f1b|1 → 0|UserController#checkPhone|
|P3-03 · ORM-01|1b25c55d7e9faf8578d240791d76a9d2de3ff75345bbba67c1a4f72c0ddf962d|1 → 0|UserInitializer#initDefaultAdmin|
|P3-03 · ORM-01|1d21f766a03fd7c3d2bc03dca642bb5fc5a631d349712cc2a7700bce302498c0|1 → 0|UserInitializer#initDefaultAdmin|
|P3-03 · ORM-01|23cabfae99875abe9e41fecd954cf3b0b7a0fdb7d506e6dc35361c02dc867a39|1 → 0|UserController#getUserList|
|P3-03 · ORM-01|2ae22348c8075369c468a94b6c1b4e09f9cd394bb7e7424109b18a10b2205cbd|1 → 0|UserInitializer#initDefaultAdmin|
|P3-03 · ORM-01|4d0a048eb17717b6402f15fee59d9d3fb907d0c79af1fdcf206fc272b2b897cb|1 → 0|RoleController#createRole|
|P3-03 · ORM-01|60555e9816cfcff55da78f67eafc2ba6e19e7093bddd065af4970e0c8a90102f|1 → 0|UserController#createUser|
|P3-03 · ORM-01|723dc903aafa5c1c4a4feab9b85fed8e672c3e4d45841ff08b79c7129f043f17|1 → 0|UserController#checkEmail|
|P3-03 · ORM-01|754542404f8ea11ed65356dd927ce7036491f44a18a4c7cef9f83da50538b144|1 → 0|UserInitializer#initDefaultAdmin|
|P3-03 · ORM-01|7b313d57a75c5d02fbc44409563b0856fd3b2c76b557cf391fdb09f0566effc4|1 → 0|UserInitializer#initDefaultAdmin|
|P3-03 · ORM-01|7bbdb1ce09aed89f539510a4daea0df173edd7ee978596661beeae37ed8cc921|1 → 0|UserInitializer#initDefaultAdmin|
|P3-03 · ORM-01|82e8e565f474d9e615ddf07f2e5de5f82dc775440e29947ba1e13c980d3243bc|1 → 0|RoleController#deleteRole|
|P3-03 · ORM-01|8361507bdab0d4fc039108941199aa1c414b749a972bbb50d17415f3ef1d59bf|1 → 0|UserInitializer#initDefaultAdmin|
|P3-03 · ORM-01|90fbc9fc5d47018792fe85932eba25cacfe92ddf4efed73a78ef545aecf47b61|1 → 0|UserInitializer#initDefaultAdmin|
|P3-03 · ORM-01|9367f8e7240b8665960445cda602df4eea7a18401c2b829ff565adbca1d42ab0|1 → 0|RoleController#updateRole|
|P3-03 · ORM-01|93d4245d4db6e0cc7989791e01081ff1b629db1aff0a5ddf49e54bf5aece359e|1 → 0|UserController#getUserById|
|P3-03 · ORM-01|9eccc095300c539117615ec59f0246f4286cce08c08e803e879b3319593d7877|1 → 0|DeptController#deptService:Lio/github/lunasaw/voglander/manager/service/DeptService;|
|P3-03 · ORM-01|a01ddec9550a671bd5582de94786a57239ccc8e370725f70d992ec371d8c21c6|1 → 0|UserController#deleteUser|
|P3-03 · ORM-01|b3dd144b48e110a72615820ea064e2070f0073c37fa57b1a702834b3dca9aa3b|1 → 0|UserInitializer#initDefaultAdmin|
|P3-03 · ORM-01|b49350cabfe4a60bf81b6482d9b7c5256b8fd0355e5194c6e0a14e45e8636e7a|1 → 0|UserController#updateUser|
|P3-03 · ORM-01|b7415c035554a25e49582b2f7ccdaa9bd79c091d814a62b9264f269faf68bbe8|1 → 0|UserInitializer#userMapper:Lio/github/lunasaw/voglander/repository/mapper/UserMapper;|
|P3-03 · ORM-01|b8bfaaba46c8b602982c9e613f1fe189ea3457a60164e066e3b18e5988375e08|1 → 0|UserInitializer#initDefaultAdmin|
|P3-03 · ORM-01|c95d6e989f4e2553e1c092e3b777d1259d8679c8a2358c9b1e7b43c3fbd88d6c|1 → 0|UserInitializer#initDefaultAdmin|
|P3-03 · ORM-01|cdc74cfa638f2f0c4b7ba3e45e9c688346daa12981d10203a5450d025a9742df|1 → 0|UserInitializer#initDefaultAdmin|
|P3-03 · ORM-01|d2cddcdf8191c8089141d9fd2217ccabaa814061f7930f32835c186933168225|1 → 0|UserInitializer#initDefaultAdmin|
|P3-03 · ORM-01|de7ee909986de2a2d0e131e0462a68b8d5258b60caad853758618587e2f3106d|1 → 0|UserInitializer#initDefaultAdmin|
|P3-03 · ORM-01|e1f93c67a82ed014353197dd5ba9d37d115dc44aea00a77a1f79c1827f921903|1 → 0|UserInitializer#initDefaultAdmin|
|P3-03 · ORM-01|e4539a2264dde9002f50e80004212bf76219ad60f64dc802a62f269da014eb36|1 → 0|RoleController#getRoleList|
|P3-03 · ORM-01|f092943837ce8276b3568af1d7cc3b7f53871e95b251079085a4d453c680110c|1 → 0|UserController#checkUsername|
|P3-03 · ORM-01|f89487c3537cc76747ddf2d0672c28c5aa037dda8cab45b321de3a52ad39d59c|1 → 0|UserController#userService:Lio/github/lunasaw/voglander/manager/service/UserService;|
|P3-03 · ORM-01|f9868e57eb7b1dc73a83471c37c469c8c12e64582f06cf40470804190ed8bb61|1 → 0|RoleController#getRoleById|
|P3-03 · ORM-01|f9aa428ab844e8b1c427e535ffee7e6f893492ae141acc732e7a1aa7b5e2b61a|1 → 0|RoleController#roleService:Lio/github/lunasaw/voglander/manager/service/RoleService;|

**V47 的第二项决定及 V28 的边界** 用户另行批准仅处理 MySQL 的 tb_push_proxy.schema 映射。原接口 POST /api/v1/push-proxy/get 和 PUT /api/v1/push-proxy/update 对有效输入因 SQL 错误返回 HTTP 200、业务码 600207 和“推流代理操作失败”。修复预期为 HTTP 200、业务码 0 和“操作成功”，有效更新会写入。核查全部复用该列的创建、读取、更新、删除、分页、启停与状态分支，不改库表、入参或其他方言。审批不代表已验证。

用户在事件会话选择保留 PersistentVisionClipArchive.eventMatches 及指纹，先验收可独立部分。该方法在同一连接上核绑定并提取时间。归档 row、eventMatches 与二者依赖的 VisionPluginEventCore.query、write 四条暂留，P3-01 不动。隔离试验不进入本次交付。

Apifox main 两页共 602 条定义，按方法和路径原文对比，本轮 420 条快照中有 382 条可直接匹配。其余含路径模板和别名差异，未判为缺失。设备、通道、节点、推流及告警的 24 处定义逐条回读，没有响应示例或关联的独立调试用例。项目自动化用例清单总数为 0。保留脱敏标识及版本时间，不用手写接口样例补缺，运行回放与同版样例验收分开。

**V28 与 P3-02 第一组** VisionPluginEventStore 负责事件、任务、计划和读取窗口的 SQL。VisionPluginEventManager 在序号锁内核对站点、属主、执行代次、租约及摘要，并统一写游标、事件和 outbox。两个 Spring 写入口共享同一个事件 Manager。沿用原有独立提交行为，外层回滚保留已确认事件。

- 首版模拟提交失败后残留 outbox。Spring 恢复自动提交前必须先回滚。复用同一数据源且已配置提交失败回滚的事务管理器，其他情况延迟创建事件专用的 Spring JDBC 事务管理器，不改全局设置或注册额外事务 Bean。首次注入测试中原版仅记录外层一次启动，候选复用预期为五次。最终选测开发、独立各 23/23，无跳过。
- 独立复验三库各 53 条业务 SQL 的顺序和文本一致，归还后活动连接为零。SQLite 和 PostgreSQL 延迟外键使真实提交失败，回滚后游标、事件与 outbox 均无增量。MySQL 用注入故障核提交失败，另用真实唯一约束核 outbox 写入失败。并发等价载荷返回同一回执，不同载荷只有一方写入，另一方报 409。旧版写入、候选续写、旧版回读已核对。未接实际客户插件或生产认证链。
- API-01 的 reviewSignals 中 VisionPluginEventCore 有一处类级提示变化。openLocked、stop 的内部函数、sameScope 和 appendLocked 的 400、403、409 常量随业务状态迁到 Manager。运行时核对原异常、状态和错误码。420 路由、226 个模型、69 组错误及其他契约项相同，12 个校准场景输出字节未变。V29、P3-01 未动。归档四项尚保留。
- 清退 V28 三条四次、P3-02 十四条十四次。清退前 16/17，仅原编译边界记录待删除。清退后 cleared 17/17。没有新增、移位、扩大或变更源码指纹。回退时整组恢复两处 Spring 装配、原服务和对应仓储，原表与历史事件格式不变。

|审计与规则|指纹|旧 → 新|原类和方法|
|---|---|---|---|
|P3-02 · ORM-01|1d81989bb2216aae4504365a46ac813323de3eda633824896c12c123a80ab7fe|1 → 0|VisionPluginTaskPlanning#catalog|
|V28 · ORM-01|26bb0ff6e752d5407459dc36f810e2cf54e29437006c77689e27cc7cc15b1947|2 → 0|VisionPluginEventCore#appendLocked|
|P3-02 · ORM-01|2918bd05e4f8973c43fc84f6030704d17edc467789242e1f8564b953df67795b|1 → 0|VisionPluginEventReader#read|
|P3-02 · ORM-01|2db39f39c3a07ff259b3ed796f0f7d376970b7a94e0662790e8f515c443b8ba2|1 → 0|VisionPluginTaskPlanning#detail|
|P3-02 · ORM-01|3678747751db045cbb642c5992294b9326a81edff1fa11271ae419e87a66b21f|1 → 0|VisionClipEvidence#event|
|P3-02 · ORM-01|37044417855e86298c0030d49d6a7ad55e81709673108a25f3d72cb5eded6d2c|1 → 0|VisionPluginRuntimeTask#pin|
|V28 · ORM-01|380586b1a6803eb33a01c3b7449341134f0c4582f58dbebcb92390ad8298c088|1 → 0|VisionPluginEventCore#readOutbox|
|P3-02 · ORM-01|44521b985d71fe1bd2a5067cb06ee97d3e867d5bc288c7f314f1c460954ce624|1 → 0|VisionPluginRuntimeTask#currentLease|
|P3-02 · ORM-01|55d35d0510f71d22f6dc9132b1e24edf8302cb85929104da5ef381088cb673cd|1 → 0|VisionPluginRuntimeTask#mayRead|
|P3-02 · ORM-01|7aebb7502536f341ad8a06b1a61a2ba93503604cbdc64222884858a22e64aa3b|1 → 0|VisionPluginEventReader#read|
|P3-02 · ORM-01|abc9b88c4045b8d3180bd6efe8826181f637736d9158b64bd85dd755e623907d|1 → 0|VisionPluginTaskPlanning#lambda$create$3|
|P3-02 · ORM-01|ac11e09c5aad2d14668fafb92a19a78571828c724840920925843475fd6f2ecf|1 → 0|VisionPluginRuntimeTask#nativeTask|
|P3-02 · ORM-01|bb1dc399feb61d791d03c1461226237e7cbf9c6124cd98318b51a6bf68e4512e|1 → 0|VisionPluginTaskPlanning#published|
|V28 · ORM-01|d69015c7db12427e3ef570bcb26227600a96876e940c5f7ec669ecc486b53b9c|1 → 0|VisionPluginEventCore#state|
|P3-02 · ORM-01|dcf6c746a2daefdd35d2a6c9d3a564c8f7bf551d0f4567bce0e125bc274376e4|1 → 0|VisionPluginTaskPlanning#list|
|P3-02 · ORM-01|e8b2d4c925cc4f095a22a6813a96dbd240cc04f1b14979e26dada699e43ce39b|1 → 0|VisionPluginTaskPlanning#existing|
|P3-02 · ORM-01|f13bc8ae142202517594e2c8fcf97b4e13b41e5d28b59610e84e565731b90f02|1 → 0|VisionClipEvidence#event|

**推流删除条件补充取证** MySQL 列名转义试验暴露了与媒体节点 V06 不同的删除路径。隔离三库每版各 9 次实际 Controller 调用，共 54 次。每次预置两行，三条 DELETE 分别只指定 ID 2、使用空对象和仅指定 schema。MySQL 原版 deleteOne 返回 600005，deleteBatch 和 deletePushProxy 返回 600207，库内仍有两行。列名转义试验及另两库原版在没有有效条件时都返回 HTTP 200、业务码 0，批删清空，两个单删入口删除一条未指定的记录。deleteOne 在删除前会尝试停流。使用 ID 2 的成功对照仅保留 ID 1。未对接真实媒体设备。首次探针错误地假定写入必有参数，遮蔽了无条件批删，已去除探针拦截器并重新回读。此风险须单独处置，不以 V47 的成功路径推断可以发布。

**V14 通道和配置，P3-03 与 P3-04** DeviceChannelManager 的业务键读取与 DeviceConfigManager 的按键查询收窄至私有。通道单查、列表、分页改为包内，Web 移除未使用的持久化 Service。单条和列表均按原 11 列显式过滤，保留空串、零、时间值、单条 limit 和分页顺序。两个版本各核对 2006 个类文件，未发现外层生产调用或按名反射。直接链接内部 Manager 的仓外 Java 二进制仍可能受可见性收窄影响。V34 八处未改。
- 开发新旧各 6/6。独立复核三库每版 193 条 SQL，另验 66 条写入及回读语句。验证重复通道、缺失设备、三种缓存键、事务内锁定、更新及删除回滚、提交、跨设备隔离与重新读取。单查权限覆盖匿名 401、普通与管理员成功、不存在的业务拒绝。未逐条回放其余 12 条通道路由或实际 SIP。
- 默认 PostgreSQL 配置读取在旧版及候选均有五种 SQLSTATE 42883。device_id 的 bigint 列与 String 绑定不匹配。仓内未见该 Manager 之外的调用，SQLite 和 MySQL 读取正常。该项仍有功能缺陷，单列跟踪，不用连接参数实验代替通过。
- 精确清退六条 MGR-01 和三条 ORM-01。剩余 ASM 69/69、源码 13/13，总计 82/82。无新增、扩大、移位。包含单独验证的推流修复，接口清单仅沿用事件第一组的类级提示。cleared 17/17。

|审计与规则|指纹|旧 → 新|原类和方法|
|---|---|---|---|
|V14 · MGR-01|2d73b451158d697add91ef9adb2340b278ef3de7c5727abf2c21b5988ade208b|1 → 0|DeviceChannelManager#listDeviceChannelDTO|
|V14 · MGR-01|33dfada26fd5c266508e24fb29308193e2f8f76e84190b5ebb7124e88f80175b|1 → 0|DeviceChannelManager#pageQuery|
|V14 · MGR-01|3a5f1b566a0b2a37a28a8e72eb7f74e4425db55ca56b44e655502e6edd424db7|1 → 0|DeviceChannelManager#getByDeviceId|
|V14 · MGR-01|47afa4be5da6447b5da3230d41c1c4c4eef83f938ff418cf7861f9ef3679febc|1 → 0|DeviceChannelManager#pageQuery|
|V14 · MGR-01|5680ef8b4efa8c378e4b245fd9212493bc23901799f96d72ffbbe0c10335bcb6|1 → 0|DeviceConfigManager#getByKey|
|P3-04 · ORM-01|7ae587841145a2edb80fe5d4f02dc27ed768ce5d220fae2592c93a9277523e84|1 → 0|DeviceChannelManager#listDeviceChannelDTO|
|V14 · MGR-01|ccd684cc241f7bda39a96270960f85967745e3f3aad9188b0f60828d9707c005|1 → 0|DeviceChannelManager#getDeviceChannelDTOByEntity|
|P3-04 · ORM-01|ef13ed99caf705437e23952ae07e360243fd78f3466cbc2deed20c5d1a7e8d93|1 → 0|DeviceChannelManager#getDeviceChannelDTOByEntity|
|P3-03 · ORM-01|f3be173bf7109c48f6c934dca0b07c34c7368548d589a2efbb61c90f53f0a45a|1 → 0|DeviceChannelController#deviceChannelService:Lio/github/lunasaw/voglander/manager/service/DeviceChannelService;|

**推流删除保护的独立决定与候选** 用户已单独批准三库的 DELETE /api/v1/push-proxy/deleteOne、deleteBatch、deletePushProxy 无有效条件统一返回 HTTP 200、业务码 500、“请指定有效的推流代理删除条件”，无 data。停止及查询之前按实际谓词拒绝。单删保留 ID、代理键、应用与流的优先级，批删按全部有效条件。保留零、空字符串、有效条件混合和未命中语义。Manager 同步检查实际删除 Wrapper。不得在缺少删除保护时单独部署 MySQL 列映射。

- 旧版三个新增拒绝例均错误成功，另四个对照通过。修复后独立删除选测 8/8，full 17/17。映射与删除组合选测 40/40，full 17/17。组合三库各 76 个 MockMvc 请求覆盖 15 条路由。相对仅转义的试验，每库 9 个无条件请求改为批准的拒绝，另 67 份响应、数据库状态、缓存、外部替身调用和 SQL 记录均相同。27 个拒绝请求另在关闭 SQL 记录器后重放。均保留两行且无缓存或停流动作。有记录器时同时验证零业务 SQL。实际外部设备和完整认证链不在这组证明内。
- MySQL 仅为 PushProxyDO.schema 的列名加反引号。其他方言不安装包装器。对不同方言各用单独应用或顺序重启。压力试验在同一类加载器中同时保持两个不同方言的工厂时，MyBatis-Plus 的共享列缓存会使旧工厂按 schema 的 Lambda 条件发生错误，24 次中 4 次。现有 15 个入口不构造此条件，仓内只见单个应用工厂。没有证明多工厂同时运行兼容，未改全局缓存。

**V14 设备查询与 V22 的持久化调用** 六个文件调整。Controller 由 DeviceAssembler 转换，Manager 只接收业务查询模型，分页和计数共用 13 个显式等值谓词。保留空串、零、时间和原始 extend，单条及列表仍执行原有解析及八字段筛选。移除未使用的持久化 Service。V22 四处 Web 绑定保持原样，留给 B3。
- 开发与独立复核各自对两版执行 20 个关联方法和 4 个 HTTP 探针方法，零跳过。独立比较 6 个 GET、77 对请求，核对身份、响应头、状态及正文摘要。三库各版主探针共 381 条 SQL，补测 66 条，验证非法扩展、排序、写入、双键、锁、心跳时窗及回滚。历史非法扩展可能导致分页转换失败，精确计数仍可命中。
- 仅在内部 DeviceManager.getByDeviceId 直调有返回模型差异。旧 DO 的 extend 由带默认值的扩展对象重写，新的 DTO 保留数据库原串，extendInfo 仍有原默认值。仓内仅找到测试使用，HTTP 不依赖这个中转。方法参数、返回类型和可见性变化可能影响仓外 Java 二进制，未验证外置插件。
- 独立复核签收下列 13 条。174 个变动路径，ASM 56/56，源码 13/13，总计 69/69。清退前唯一失败对应这批旧记录，无新增、扩大或移位，cleared 17/17。该轮使用已验的删除前置保护，不含之后的同 ID 修复。

|审计与规则|指纹|旧 → 新|原类和方法|
|---|---|---|---|
|P3-03 · ORM-01|0d0d3e7f85de24b2567d7897af38fd2017881d4bbd18de0e2e0d4e8e55860f5f|1 → 0|DeviceController#getAccount|
|V22 · ORM-01|1685a5cbfa6132b1212064da68be9b76488a4868d71e3077328c431ec4e5569e|1 → 0|DeviceController#getAccountByEntity|
|V22 · ORM-01|22aff74e4a1527d15c864ae7dbabc8fd917eed3b5ca5df7f945090093352cda0|1 → 0|DeviceController#listPageByEntity|
|P3-03 · ORM-01|2b16e796c6657dd36b50b5b82ae2adca2c99b9892e06742a37cf302a67314f58|1 → 0|DeviceController#getAccountByEntity|
|V14 · MGR-01|4cb41ffeeb660b52dd18cc1967da3cee3aa48545552a1bdfef16f228eb5f3617|1 → 0|DeviceManager#getByDeviceId|
|V14 · MGR-01|68952b9f33e08035cf60c97d028289d3a778b9a4b32d67e84104d684b5ee77b7|1 → 0|DeviceManager#list|
|V22 · ORM-01|cd185e44ca171cf2638b9be9ec6c508905711e0ddd74703fbd8e22215dd033e0|1 → 0|DeviceController#listPageByEntity|
|V14 · MGR-01|cff31738349c01e05fbefd360be6a9eccac67daaa103962bdd991a2d95efe394|1 → 0|DeviceManager#listDeviceDTO|
|V14 · MGR-01|e0c53f36ef0b31c4ec63da0919064c5aa2d578c6f412edf8890a34d9f22929be|1 → 0|DeviceManager#pageQuery|
|P3-03 · ORM-01|e16c6dae06e6b09ba30b82e4eda6b0b6bc5479ec66d2e113b7ac771d0b3c1da2|1 → 0|DeviceController#deviceService:Lio/github/lunasaw/voglander/manager/service/DeviceService;|
|V14 · MGR-01|e6bd1c35f50f2955948a4d1e3f55f3e5561afc8a5adfe9a34ed06075b4aa4e24|1 → 0|DeviceManager#getDeviceDTOByEntity|
|V22 · ORM-01|ea54f268b07b39614164757b7d85e6627108dc862a61a5de17c7c84cbe0ff504|1 → 0|DeviceController#getAccountByEntity|
|V14 · MGR-01|f4a3943adf607310eca79b6a3d7a152c57e91f4efc511fd423795490d8a91201|1 → 0|DeviceManager#pageQuery|

**推流删除保护的直调复验和新增决定** 第二版对 PushProxyBizServiceImpl.deletePushProxyWithTermination 在查询前检查有效条件。首版服务可停流后才拒绝，二版保留 ServiceException 600005“业务异常”，提前拒绝。独立版和叠加 MySQL 列映射版分别 9/9 通过，三库每版 HTTP 72 次、Service 和 Manager 各 18 次无效输入均无业务 SQL、停流或缓存副作用。组合版 216 次有效 HTTP 中，原有 PostgreSQL 多行条件两次发生停删错位。两项分开判定。
- 用户另行批准 DELETE /api/v1/push-proxy/deleteOne 及其业务服务在已查到目标后，停流和单删使用同一 ID。之前多行查询可停流 ID 2、删除 ID 3 并报成功。修复要求目标已消失时保留其他行，沿用未命中的 HTTP 200、业务码 500、“删除失败”。远端未确认仍能按该 ID 删本地。未查到停流目标的混合条件沿用原有优先级。另两条删除路由不变。

**设备配置查询兼容性决定** 用户批准仅 PostgreSQL 的 DeviceConfigManager.getByValue、getSystemValue 和 getSystemValueWithDefault 对可解析为 Long 的十进制设备 ID 使用数值绑定。五个原 SQLSTATE 42883 读取场景将按既有语义返回配置、默认值或 null。非数字、越界输入、其余方言、表和连接配置不变。单独复核，不用通道的结构验收替代。

**V14 媒体节点和区域选项，P3-03 及 V38 持久化调用** 八个文件调整。MediaNodeQuery 复制五项筛选值，MediaNodeCriteria 保留仓内实体调用。单查和删除等值，列表仅对名称和主机使用 LIKE。分页改为 14 项显式条件，两个标志按 Short 绑定。区域选项查询不附加条件，保留 ID 过滤、名称回退和按整对去重。V38 四条原 Web 绑定暂留。四个内部 Manager 描述符已变更，独立链接确认旧描述符失效。仓内已重编，仓外二进制和直接传入 Wrapper 的源码有兼容风险。
- 开发新旧各 25 个业务方法和 5 个 HTTP 探针方法通过。独立验收各 25 项与追加 16 项通过，67 对实际回环 HTTP 和 72 对 MockMvc 分别核对身份、状态和响应字节。三库共 372 对 SQL，除 WHERE 外层括号外，绑定类型、次序、状态回读相同。V06 无谓词时零查询。V16 删除和改名核实主键、新旧业务键的事务内保留、回滚与提交失效。
- 独立签收下列八条，180 个变动路径的隔离组合已核对。ASM 48/48、源码 13/13，合计 61/61。无新增、扩大、移位，cleared 17/17。API 结构和运行校准不变。该轮使用已验的删除前置保护。

|审计与规则|指纹|旧 → 新|原类和方法|
|---|---|---|---|
|V38 · ORM-01|0399b14c2b2f443af7a7f6bc117961a36c02cb37f68ff52478e27aa5a1acc336|1 → 0|MediaNodeController#listPageByEntity|
|V14 · MGR-01|14e4c08ddca2d3bf0e265940d64844bce9449931ffbdb22f91184db9193d6f8a|1 → 0|MediaNodeManager#listMediaNodeDTO|
|V14 · MGR-01|5061287bf083538817f22ca2dfa94641c74133338b420a2d5122a7ff896a8d10|1 → 0|MediaNodeManager#deleteMediaNodeByCondition|
|V14 · MGR-01|54ae08a3c23b59b3fd2f06c13280e664d6932f2f20f5fb69d77ee94e3ed2c6ba|1 → 0|MediaNodeManager#pageQuery|
|P3-03 · ORM-01|709d240c03670414f65eb78f6ae1daa4fc821e455559d17fcf1932dd14ef2357|1 → 0|RegionalMediaController#nodeOptions|
|V14 · MGR-01|8d43760d04a651078c263ca0eb089108476c349c41f4473d65be6d3d427572c8|1 → 0|MediaNodeManager#getMediaNodeDTOByEntity|
|V38 · ORM-01|8f1a56e4958920dc8d869b5948a58024c091ad5ffb8b01ec560ae2b9c97289d3|1 → 0|MediaNodeController#listPageByEntity|
|V14 · MGR-01|bcd75748dce3f496869f3adbf0e34add6fb3b7e43266c70346a5bbe904aa46ef|1 → 0|MediaNodeManager#pageQuery|

**V47 和删除保护的分项签收** 独立映射验收核对 26 张表、375 个主键及字段和 373 个映射语句，仅 MySQL 的 tb_push_proxy.schema 发生转义。独立旧映射 33 项有 3 项失败，修复 33/33。三库各两版共 456 次已认证回环 HTTP，另有 180 次身份拒绝。覆盖 15 条路由。MySQL 有效 get 和 update 恢复成功，旧版 1064 阻断的更新已按实测参数落库。两个 ID 冲突时不发 SQL，不存在时不写。SQLite、PostgreSQL 各 76 对响应字节一致。单独放行映射会恢复无条件误删，按组合验收。
- 单独处理 deleteOne 多行错位。选中完整记录后使用同一 ID 停流和删除，不修改调用方 DTO。停流期间目标消失返回未命中。三版遗漏了最终读取与 DELETE 之间的删除竞争。四版仅在已选 ID 的删除影响零行时回读，确认已消失才返回未命中，仍有记录、回读失败、数据库拒绝一律保留系统错误。未查到停流目标的混合条件继续使用既有优先级，其他两个入口保持原规则。
- 四版选测 46/46，独立验收 28/28。三库重放 81 个场景，对照版共 39 次目标错位，修复后无错位。另验 228 次 MockMvc、48 条 V47 和 65 条映射及启动记录。独立四版三库 324 个常规 HTTP 场景，其中 72 次无效条件拒绝，外加服务及 Manager 无效调用各 18 次，均无业务 SQL、停流和失效。真实零行且已消失 18 次全部返回 HTTP 200、业务码 500、“删除失败”且无 data。仍在 15 次、回查失败 9 次、数据库真实拒绝 9 次均保留 600005。独立停流 21 次保持原响应及状态。
- 限制包括首次条件查询故障后原逻辑可继续本地删除，外部直接删库可能未清缓存，未验证同 ID 被重用、真实 ZLM 故障恢复或多方言并存。多方言工厂并存时当前生产调用未见漂移，额外构造的 schema Lambda 仍有共享缓存风险。

**PostgreSQL 设备配置专项签收** DeviceConfigManager 在 Spring 装配时复用 DatabaseTypeDetector 识别方言。每次初始化增加一次已关闭的元数据连接。只对 PostgreSQL 可解析为 Long 的十进制设备 ID 使用数值绑定，原查询和公开签名不变。
- 开发和独立选测分别旧版 4/5、候选 5/5。独立复核动态和单数据源，每版实跑 252 次读取，原五类 42883 均恢复，授权的 54 次从 setString 改为 setLong，另 198 次的绑定和结果一致。包括 PostgreSQL 30 次不可解析及越界仍抛 42883。未改变其他方言的隐式转换。启动期无法检测、异构切换及手工装配未保证。

**B2 本地交接** 按 B1 结束的 53 路径清单比较，B2 组合共 181 条变动路径，其中 128 条新纳入、14 条在原清单上更新。独立验收按批次及冻结输入记录，组合 full 17/17。相对 B1 的 228 条、229 次再清退 167 条、168 次，合计余 61 条 61 次。此处按实施轮次计数，含原归属 B2 的 161 条、162 次，以及归属 B3 的 V22 四条和 V38 两条 ORM。无新增或计数扩大。V17 两个编解码问题继续在 B3 核对。按用户决定保留 V28 与 P3-02 的四条归档依赖及原事件匹配方法，未将其计为完成。B3 仅按各项授权推进。

### 5.5 B3 验收与清退

**V48 存储测试位置与发现** LocalImageStorageServiceTest 原样移动到 Web 的同名包。源文件及编译后的测试类摘要分别与原件相同。开发和独立复核在两版各发现七个同名方法且只执行一次，均通过。覆盖暂存与提升、越界与符号链接拒绝、上限与失败清理、过期时钟、同名对象保护和非原子回退。没有修改生产代码或历史指纹。
- 原单独运行 Integration 的仓外任务将不再发现本类。现有 scope.py 用删除和新增分别判断，若只提交迁移，旧路径删除会超出小改动选测白名单。未修改检查器，未单独提交，也未把本地选测当作 CI 结果。

**V25 代理运行状态复现** 三库实跑单条和批量同步均无 SQL 或外部调用。工程固定 ZLM 镜像在隔离网络内用本地 FFmpeg 和两个媒体实例实测，源流已在线时目标可拒绝连接。接收实例终止后，源流仍在线，列表仍有键，代理详情状态从 0 延迟转为 1。不能仅凭源流在线或列表中存在键而认定推流成功。该结果限实测版本，不据此改变公开返回。

**2026-12-15 · V34 通道转换** 通道 Manager 的八处旧调用改经已有装配器。保留历史静态入口和值语义，原读写分别覆盖空扩展、非法文本、写入 JSON null 与原始扩展值，避免向旧数据补写默认值。开发两版各 8/8，独立两版各 9/9，未跳过。独立三库两版各 345 条 SQL 及绑定参数仅排除运行时生成的时间后逐行相同。另有真实应用 HTTP 的 5 组写和 10 组读按状态、长度及正文摘要相同。
- 组合扫描初跑 16/17，唯一失败列出本表八条。逐项核对并清退后 17/17，余 ASM 40/40、源码 13/13，共 53/53。未新增、扩大或移位。契约仍为 420 路由、226 模型、69 组错误和 12 个运行校准，原视觉事件人工复核信号保留。这项签收不涵盖并行的 ONVIF 错误分类。

|审计与规则|指纹|旧 → 新|原类和方法|
|---|---|---|---|
|V34 · MODEL-01|679e12cdc8101f8ddd1300dac7fbb143d98729be95466092ee517ce6e317e3f6|1 → 0|DeviceChannelManager#createDeviceChannel|
|V34 · MODEL-01|99b151318b4dcbc248788e1c81064b698a20f3926cd3016171a756f1b3dc15e1|1 → 0|DeviceChannelManager#getDeviceChannelDTOByEntity|
|V34 · MODEL-01|565d0194509a6d4904616e6d9d0f7a240da9331254289384ee3a8b7fe55da0d9|1 → 0|DeviceChannelManager#getDeviceChannelDTOById|
|V34 · MODEL-01|fd2566e0562cb61da9229498932216e383db6b9fff496693d5996a703f215d31|1 → 0|DeviceChannelManager#getDtoByDeviceId|
|V34 · MODEL-01|ad79e7a0567d413f17378578f9c71c6eeabc5f1587ba8bf26f5aa492e3dde8bf|1 → 0|DeviceChannelManager#listDeviceChannelDTO|
|V34 · MODEL-01|d6d68b5e88b053fd03bb969e574a8832db16cb5cc40cb02a956b4869718c7fec|1 → 0|DeviceChannelManager#pageQuery|
|V34 · MODEL-01|63e4b39cb5a166930a68b61600751a45067cc62e4a73c38e53a908afcfffd5cb|1 → 0|DeviceChannelManager#pageQuerySimple|
|V34 · MODEL-01|6cf6082ce723931167b98ae472200e7f891ff4aa60747ad7791d62eb38c8f031|1 → 0|DeviceChannelManager#updateDeviceChannel|

**V20 独立验证退回** 真实 PostgreSQL 在可重复读隔离级别下，新建和编辑的并发写入触发目标唯一约束。原事务看不到刚提交的竞争行，另一连接能读到。六次均由原 409 变为 500，超出已批准的非重复约束差异。原事务内回查方案暂不通过，单独返修。

**V38 媒体节点的三个查询绑定** 三个 GET 使用专用请求模型。单查与列表沿用五个条件，分页保留十四个原字段的等值判定。开发两版各 18/18，独立两版各 20/20 和额外分页 1/1，无跳过。161 次 HTTP 响应逐项相同，含七个删除绑定失败反例。三库冷启动与预热两轮，每版每轮各库 133 条 SQL，参数、结果、提交与回滚记录均相同。首次旧版 SQLite 出现一次热键为空，未记录延迟，随后两轮未复现，原因未证实。
- 仓内一个直接 Java 调用同步改传新模型。仓外直接调用三个旧方法描述符的二进制须重新编译，未覆盖外部调用者。契约的三个内部方法位置有变，HTTP 结构和运行校准未变。删除绑定仍用 MediaNodeDO，原 200/500 解析消息含类型名，保留该入口一条。
- 组合清退前 16/17，唯一失败为下表三条。清退后 17/17，ASM 37/37、源码 13/13，合计 50/50。从安装时清退 189 条、198 次，新增、扩大及移位均零。

|审计与规则|指纹|旧 → 新|原类和方法|
|---|---|---|---|
|V38 · WEB-01|7c26bf4e56eadf4702d6fbbc0ac30eba0d69ac869eb97cdaf4694132cbe95dc2|1 → 0|MediaNodeController#getByEntity|
|V38 · WEB-01|b10488e7b7d6f895aafc6fd34f3fd2f1fdcf6331babc14650187ba5a37767504|1 → 0|MediaNodeController#list|
|V38 · WEB-01|ce22822ef684756d3a1afbc9ec591c51f5887252c1d67f96ce417c9f545f4398|1 → 0|MediaNodeController#listPageByEntity|

**旧行为补证与待决范围** V21 隔离运行十二次 HTTP，普通 GB 设备仅因标识文本相似，单条和混批增改删均被拒绝且无写。未登记且无该前缀的类型 3 仍能新增和删除。V30、V31 分别复现接口代理回放误拒与协议清理期间中断后的迟到上线。V33 在首项阻塞后入队第二项，原分片关闭后残留一项，新投递返回 true，队列变为两项，原恒真方法仍通过。这些已复现差异均未借重构更改。

**P3-S3 设备心跳测试** DeviceManagerLivenessTest#testPatchLivenessOnNonExistentDeviceIsNoop 先创建一条已有离线设备，另选缺失标识。心跳前后回查，既不能插入缺失的行，也不能碰已有设备的任一字段。独立复核在专属副本分别注入错误命中和错误插入，旧测试两次误通过，新测试均准确失败。恢复原生产代码后再次实跑四个方法全部通过。未改生产逻辑。
- 精确清退 TEST-01 指纹 `70e68cc67b5470abe17160569882900861ff7e029c439c105d6cadcf2356ae38`，1 → 0。组合静态扫描先仅报这一条过期，其余十二条逐字段相同。清退后 17/17，余 ASM 37/37、源码 12/12，合计 49/49，累计清退 190 条、199 次。没有新增、扩大或移位。

**V22 通用设备查询绑定** 四个 GET 使用 DeviceEntityReq。十三个可写属性、类型和缺省值沿用旧绑定。单查和列表保留原解析、拒绝及默认值，分页和计数按原始扩展串查询。仓内未发现这四个旧 Java 方法的直接调用。仓外二进制直接调用须按新请求类型重新编译。V21 写入本次未改。
- 独立业务选测旧版 20/20、候选 23/23，HTTP 另各 6/6。197 组 Spring MVC、268 组真实回环 HTTP 在各自新旧版本内匹配，存在重复场景。三库每版各 158 条 SQL，只有更新自动生成的时间不同。独立核过空白、零、非法扩展、写后回读、锁及回滚。无跳过。组合原扫描唯一失败为四条过期指纹，清退后 17/17。余 ASM 33/33、源码 12/12，合计 45/45。累计清退 194 条、203 次，无新增、扩大或移位。

|审计与规则|指纹|旧 → 新|原类和方法|
|---|---|---|---|
|V22 · WEB-01|fb2d66beda7c40c62bb725690d66c2006533c186bb90e8c727f76fb77dfe932d|1 → 0|DeviceController#getAccountByEntity|
|V22 · WEB-01|5e7edbba300dd139904e8b5be8d79489851412500336e49ac4ccabc741e8a16d|1 → 0|DeviceController#getByEntity|
|V22 · WEB-01|f5f76c0798f0acd98ae5c0b003478caa1f70d7d0fa2ee65ed5bdd48f48105ebd|1 → 0|DeviceController#list|
|V22 · WEB-01|47490aecdd98d9a11ca4e9b375c4e0c299ef2b699d214fff994dd982329aa26d|1 → 0|DeviceController#listPageByEntity|

**2026-12-15 · 七项新增决策** 以下均已单独确认，按变更范围复验。前面记录的原始复现继续保留。
- V21 通用设备单条和批量创建、修改、删除只保护真实登记关联。普通 GB 即使标识相似也按原业务规则处理。未登记的类型 3 也可通过通用入口管理。已登记资产、目标键和含这些项的混批仍按各入口原 200/409 提示拒绝。
- V24 与 P3-S2 仅未知运行时及受检异常由原始文本、null 或带前缀的原文改为“系统异常，请稍后重试”，HTTP 200、业务码 500 不变。业务、参数、身份、账户、网络和断连专用处理不变。
- V25 原单条固定 true、批量固定 0。仅按节点及代理键确认唯一未被并发替换的目标，确认连通或断开才写在线状态并返回 true。缺失、无键、超时、未知为 false 且不写。批量只处理 enabled 和 status 同为 1，返回成功核实条数。
- V30 接口代理中的 GB 处理器可按显式能力回放，成功由误拒 400/600001 变为 200/0。V31 等待中断先取消尚未完成的 future，阻止清理阶段多发 live.ready，HTTP 和业务码不改。
- V33 停机拒绝新事件，offer 返回 false，派发保持 void。已接收按分片顺序排空，保留 10 秒强停和原运行期队列策略。
- V38 仅 DELETE /api/v1/mediaNode/deleteByCondition 请求体不可读返回 200/500、“请提供有效的媒体节点删除条件”，无 data。其余入口及已绑定的 V06 原空条件提示不变。

**V37 区域采集规则的单项输出** 创建、详情和禁用经 ImageCollectionWebAssembler 返回 Web 层 ImageCollectionRegionRuleVO。保留字段、可空的最近评估毫秒值、地区标签、长整数和状态。快照把这些端点的 data 标为 Void，不能替代实际比对。旧测试中三个 Path 参数使原选测报告不识别，改为每个测试实例独立的临时目录字段，未改原样例及断言。候选业务开发与独立复验各 6/6。独立两版各 5 个探针及 17 个门禁方法通过，无跳过。48 次固定输入的原始响应摘要一致，另 21 次对照仅替换动态 UUID 与创建和更新时间。实测幂等冲突、重启、禁用、游标和越权拒绝。
- 三条 Java 定位信息的响应泛型改变，擦除后 JVM 签名相同。仓内未发现直接消费旧泛型的方法。外部强制转换或反射调用者未验。没有清退额外指纹。N02 的 CreateCommand、Capabilities 及 RulePage 未改。

**V30 和 V31 的回放及中断验收** 开发和独立复核使用同一份四文件清单 fff60db8f1ffe1de1f72d892858949bfe84ed16b0c979a6f2f58639e5edab1cc。旧版五处失败。候选独立执行共 37 次，含 7 项额外验证和 4 项复跑，全部通过，零跳过。原 GB 直连实现和级联路径不变，新增能力方法默认关闭。GB 接口代理的 /playback/session 和 /playback/start 均由 400/600001 恢复到 200/0。仅直播和未知协议仍拒绝。检查归档、锁、权限、会话及实际 15 秒超时。
- 直播和回放在等待被中断时仍为 200/700003。取消先完成则同源迟到事件不发 live.ready，正常完成在先则只发一次。正常释放及双重异常都验证解锁后恢复中断位。中断叠加释放错误的 200/500 原文交给 V24 一起复核。保留新增的 ASYNC-01 捕获提示 a8cde09710209bb465eb6b9006142de0a53ece313f07a52803f7539897d1ce57，未启动新的生产线程。没有实测设备、跨实例 SSE 或远端资源最终回收。清退后 17/17，剩 32 条字节码和 12 条源码记录。

|审计与规则|指纹|旧 → 新|原类和方法|
|---|---|---|---|
|V30 · SPI-01|7a3f5bf0c925404e41d687376b2b228d50fcae056650381b252240667bf89ff9|1 → 0|MediaPlayServiceImpl#establish|

**V33 停机接收与队列排空** 清单 4b276f51dc6e436e4e65002ea3a9bbeaf80c78da9dd9d5f89b9a09bd14995cf8。开发最终 21 项和独立复核的 31 个不同方法均通过。独立复核含 3 项复跑共 34/34，另验原恒真断言误过、旧实现 3 项失败及停机空操作的预期超时。分片关闭后 offer 返回 false，dispatch 保留 void。消费线程等已准入的投递完成再退出。运行中重复 start 不另开消费者。关键入队等待实测 5.005 秒，强停 10.006 秒。超时后发出中断，无法强制第三方调用立即返回或保证剩余事件处理完毕。未接真实设备。
- 清退 TEST-01 指纹 `91196ebb380784be20bd6465b73736d5b3c6db6083e5201b70a8eeb0a10fe921`，1 → 0。其他源码记录逐项相同。中断捕获随入队逻辑从 offer 移到 enqueue，ASYNC-01 人工提示 eb1055bfec4685b3052a8408221fbd5a530c5ff8bbd08dd6688cb9c8b165f7c3 变为 63dee7cf2aad42edbe4a9196d7dc8d5bdea4705366e92f40fa2ac6b12e517e71。已测中断返回和标志恢复，提示不计清退。组合 17/17，剩余 32 条字节码、11 条源码，累计清退 196 条、205 次。

**V38 条件删除绑定与真实断连** 删除入口与三个已验 GET 复用 MediaNodeFilterReq。仅 DELETE /api/v1/mediaNode/deleteByCondition、实际处理器匹配且不可读，返回 200/500、无 data、请提供有效的媒体节点删除条件。已正常绑定但无有效条件仍由 V06 拒绝。首版验收时 40 个不可读输入有 10 个含断连字样而误返回空正文，拒绝清退。返修清单 e6ef624e7ad476720ec9cc575319bd18b15bdc0513d6a9f95c9a62333ecf1227。开发和独立选测各 14/14，额外不可读输入 40/40，另 22 项响应保持原样。三库对照 6/6，每版 390 条业务 SQL，实参、事务、结果及缓存一致。
- 真实 TCP 断流的首轮探针有临时状态行、预读和异步回调假设错误，保留失败并分别复验。消息转换器直接读到 ClientAbortException 或 SocketException 时新旧两版均不写回。原普通 JSON 预读过滤器可能先丢弃断连原因并传空正文，不能保证此时识别到断连，未扩大修改范围。该路由在全局处理器产生一处额外静态提示，已对照方法、匹配属性及旁路。Java 直接调用的参数类型变化，仓外调用未验。组合清退 17/17，余 31 条字节码和 11 条源码。

|审计与规则|指纹|旧 → 新|原类和方法|
|---|---|---|---|
|V38 · WEB-01|66d623ea339a61aa369b353d69189d84a540a34da3885368367ec04662451e9f|1 → 0|MediaNodeController#deleteByCondition|

**V20 手动登记和修改的约束分类** 仅手动新增和编辑。真实重复保留 HTTP 409、业务码 409 及原提示，资产缺失沿用自己的 409。非重复约束失败为 HTTP 500、整数 500、无法完成 ONVIF 操作，无 data。确认、自动发现等非手动路径不加入事后复查。未修改表和连接配置。增加引用既有 pgjdbc 类型来核对结构化错误，仓储 POM 的既有驱动从 runtime 变为编译可见。依赖树核对有 6 个作用域差异，运行依赖相同。当轮离线缺少打包插件。后续已在独立仓库补齐并复核 Web 可执行包，见本页当前进度。
- 旧版误判非重复。历次独立复验又检出 PostgreSQL 可重复读下看不到获胜行、标签索引同时冲突和自定义触发器写入另一地址。最终两件增量清单 bfa03eba5b6c5566d6b96341ed5f3e8444ff8bba6036d195f3e7f4997db9f698。以保存点恢复可查询状态，核对关系、当前地址及不同持有者。可重复读和串行化在原事务和连接退出后才补查。独立对照前版 31/35，修订版 35/35，零跳过。另验每版 28 次请求，修订版 16 次异址均 500，4 组同址各一个成功和一个 409。16 次补查都在回滚和归还连接后，拒绝时两表及缓存双键未改变。MySQL 和 SQLite 复用相同分支与表结构的三库实测，不重复计入。
- 复查只反映读取时点。加入活动外层事务不再借连接，序列化失败、非目标异常和复查异常不可据此断言真实重复。未覆盖外部自定义事务、读写分离延迟、全部历史触发器或线上压力。无额外指纹清退。

**V46 视觉事件帧与相邻边界复核** 候选 8deaae6c5cdaf434715c11be01fa2522b28362968c28db48b10d28bb7b986636。FastJSON2 在局部显式保留声明顺序、空字段和大整数。旧版与首次方案 1168 组出现 10 组转义差异，仅规范实际控制字符的十六进制大小写，字面反斜线不变。旧版 3 项，新增两项先失败，修订后 5/5。另 76056 组 UTF-8 实际字节一致。独立复核 V46 与 V29 在仓 9 项、补充 5 项全过。四个 HTTP 窗口逐字节相同，第二帧编码失败 503 且无响应体。早期测试副本另含一条 V30 旧过期，前后均无该命中，已更正原证据说明。主仓组合先报 V46 两条过期，精确清退后 17/17。未验证真实前端、代理转发和全站过滤链。
- V29 保留全部三条。补充平面字符、控制字符和短指数摘要有差异，重复键和深度拒绝也不等价。旧 SQLite 幂等重放没有多写游标或 outbox。短指数边界另补一对断言，待复验。
- V25 第二轮 53 项、原反例 7 项、固定 ZLM 回环 6 项均通过。三库 461 项观察中，实际 Manager 在 MySQL 同秒重建同号同内容时出现单条及批量误写，状态不变时仍误计一条。SQLite 默认时间同样有一次误写，非标准六位小数时间有两次保守拒写。此项不随本单接入，不清退。
- 当前字节码 29 条、源码 11 条，合计 40 条共 40 次，累计清退 199 条共 208 次。未改契约基线、例外或检查器。

|审计与规则|指纹|旧 → 新|原类和方法|
|---|---|---|---|
|V46 · MODEL-01|c6dcd6cdbc2a3155d07d0b5c6d0b4b7795f1d5797561bad3e6c26f1e86dcdb8c|1 → 0|VisionPluginEventReadController#<clinit>|
|V46 · MODEL-01|d9c5d8a9f04d5cb69427f34044d9ae29aac958d519e0b00c7b9ddff73f901fb2|1 → 0|VisionPluginEventReadController#stream|

**V24 与 P3-S2 未识别异常处理** 清单 e8e4ea6af7663232c9281575e9993da9d00bd533b4ef2b4126ab75acfc8b3099。全局处理器及切面将未识别的运行时和受检异常统一为“系统异常，请稍后重试”。HTTP 200 和业务码 500 保持。既有业务、参数、账户、网络和认证提示及断连不写回规则保留。V31 的释放失败伴随中断时也只返回固定提示，不改变标志恢复。首次复验发现两个设备读取入口扩展输入错误被误改，第二次发现原 Java 捕获路径改变。最终从 Web 请求转换点区分 JSONException 子类，原文和原 cause 保留，仓外按精确类型或异常链层数分支仍能观察差异。未将从数据库或下游取得的 JSON 出错当作请求参数错误。
- 开发最终 36/36。独立复验旧版 32/32、候选 36/36，另各 13/13 探针。两版各 120 条设备请求记录相同，五类非法扩展共 15 次直调都能按原 JSONException 捕获。含 V38 请求及真实回环断连。独立扫描两侧各 2/3，唯一失败为共同的 V30 和 V38 过期。与当前主仓组合只新增三条预期过期，按下表清退后 17/17。剩 29 条字节码、8 条源码，累计清退 202 条共 211 次。V21 另验。未验证外部 Java 客户端、三库矩阵或全站。

|审计与规则|指纹|旧 → 新|方法|
|---|---|---|---|
|P3-S2 · ERR-01|d57ea83cabc33725dacac20dceb7ff9b211090e9869bd69a072b80df9f1d8489|1 → 0|handleException(Throwable)|
|V24 · ERR-01|08dde07cb4e04fbc40670210883296258eaa9e236f2bdb5921c64c310b68d0e0|1 → 0|handleRuntimeException(RuntimeException,HttpServletRequest)|
|V24 · ERR-01|2b92858b73a57213734c1ff4eb2e640a17646983182ccff1d8ddc891040378d7|1 → 0|handleException(Exception,HttpServletRequest)|

**V52 级联对端登记** 清单 406f4a2684781c9d76bc2b0cc19753b3654d014742c0fec11bda073818188072。ManagedCascadeAttemptController 保留开关、身份、拒绝规则和 DataSource 构造入口。实际开启时导入 Manager，写登记和回读存储在 Repository。开发三库各版 42 次请求。独立复验旧版 11 方法 12 实例，加入新边界检查后 Web 直接依赖 JdbcTemplate 一项失败。候选 14 方法 15 实例全过，另有每版 114 次可比请求，新版 9 次读取旧行、代次重放及冲突，外层事务两版共 42 次请求。正常重放 200、代次冲突 409。外层事务内 PostgreSQL 重键后同一事务无法回读，保留 503，回滚后三库原行无损。未跨站或使用真实 mTLS。
- 独立治理选测 2/3，唯一失败为下列待清退记录。首次组合采集与旧证据同名，作废该次采集。原始四件扫描输出从原开发编译目录恢复，与独立复验的各自 SHA256 完全一致。新组合另起目录运行，外层复制步骤根据登记时间及输入摘要补采同轮四件输出，未改检查器或 XML。核对仅两条过期，清退后 17/17。当前 27 条字节码和 8 条源码，累计清退 204 条、213 次。

|审计与规则|指纹|旧 → 新|原类和方法|
|---|---|---|---|
|V52 · ORM-01|490a39d1ce8fdd8fdbd4d5e5d1b0c89c441a7abb809e783452069e1f44feb9ba|1 → 0|ManagedCascadeAttemptController#register|
|V52 · ORM-01|63cb1d267edf667143d957982987413ca8c0a854c54156eb5bfb82fb22f4674b|1 → 0|ManagedCascadeAttemptController#storedOwner|

**V51 告警确认输入校验** 清单 50f35bc492f8a84e4c7eaeb430a572b101da6d888a480373e215d1f6c55dd0f1。POST /api/v1/alarm/ack 保持原路由、Java 描述和 Map<String, Long>，额外键仍按原 Long 规则绑定。适配为不可变 AlarmAckReq 后校验 id，空值不再进入 Manager。独立复验候选关联 4/4，旧新探针各 4/4。32 组真实 MockMvc 请求逐条核对 HTTP、业务码、原始响应摘要及两行状态。匿名和无效身份拒绝，登录用户的原有权限行为不变。未改鉴权策略。Apifox 主分支未取得可追溯同版请求样例，未执行整站测试。冻结组合旧有记录过期导致两侧静态和 ASM 失败，本单不产生差集，无可清退指纹。

**P3-01 任务摘要与 V29 指数复核** 任务清单 0f8db8660fdbe83343c0db237aded9cd09a02dcfefe73456237e5a6a0ab9d148。仅将已校验的任务请求按七字段旧顺序、显式保留 null 交给项目 FastJSON2。默认直接替换的摘要反例成立，最终候选 192538 组字节对照零差异，SQLite、回环 HTTP 等 3/3。独立复验旧 2/2、新 7/7，两侧另各 2/2，分别对照 186064 组、拒绝 226 种字符。旧进程写入的 SQLite 23 行 × 18 列原样重放，文件摘要相同，首建 201、重放 200、冲突 409、无效 400。V29 测试清单 e419b23487831d76b387bd472e661d370126c3a7538a11ee5293783d229c24e4，短指数直传确认 scale 边界。原事件解析、字节摘要和三条记录不变。
- 独立扫描对照排除上游既有过期项，主组合 16/17 仅报下列两项过期。清退后 17/17。原 239 条 248 次，现 25 条字节码、8 条源码各一次，累计清退 206 条 215 次。其余八处读取器在重复字段、尾随对象、深度或长度上的行为与直接替换不同，保留 16 条。关联选测 Mac 实跑 14 项，13 项通过。签名历史加载在 Mac 缺少 SecureDirectoryStream 时读到 8 条，预期 12 条，换目录仍复现。离线 Linux 同源重编译原两个方法 2/2，前六次容器装配未运行。未放宽校验。

|审计与规则|指纹|旧 → 新|原类和方法|
|---|---|---|---|
|P3-01 · MODEL-01|db7ebeb291f14acb52e1207cd6ea6765e6ddbdbdcc97bb40c256f31125b87a01|1 → 0|VisionPluginTaskPlanning#<clinit>|
|P3-01 · MODEL-01|429ce6356315e92c938d77054f54fc4ec5557581f6017c68b60df27856e424b4|1 → 0|VisionPluginTaskPlanning#encode|

### 5.6–5.7 Q、E 复核与跨批次返修

**Q 首播、复用、拉流和喊话复核** V12 本地 SQLite、Redis 和直播 Controller 共 12/12 个原行为方法。9 组首播和 2 组复用注入部分失败均 200/500、已发 ready，未调用关流。会话缺失时重试再次 INVITE，引用失去过期时间或重试累加。复用不应关闭已有流。预留、媒体命令及事件总线为替身。V13 固定版 ZLM a962dde 两实例及合成源，SQLite、Redis、SDK 和三入口共八次请求。deleteBatch、deleteStreamProxy 未调用远端，deleteOne 超时也删行，均报成功且回读目标仍在线。正常单删停流，源仍在线。V42 两路同锁对照见 Q 取证。未实施上述三项外部变化。

**V32 席位及所有权独立复核** 四件清单 7d39979986f8ae4cbc766a31ec5a09572374c1720141a42c5a1aad624519dba7。TalkLease 负责席位、忙碌、所有权和续约，原会话表、锁、网络和 HTTP 处理不动。独立旧 6/6、新 8/8，双方源码和架构扫描仅见相同上游过期，确认本项不动基线。两版每次 16 路竞争，同目标仅 1 成功，多目标 12 成功。实等 45 秒续约上限、3.5 秒静默和 8 秒协商期限，回环端口可重用，接收 22 个 RTP 包，双向 PCM 320 字节一致。旧版编译的探针可直接调用新版，另核入口双权限和各自拒绝顺序。定时清理前若迟到应答恰好先于清理到达，两版仍可能恢复 ready。未调整该时序或 V42 慢信令，未接真实设备。

**V37 创建错误补验及 N02 能力和列表输出** 六件清单 9e80336092d86db7d4d1228cc4e5d0f15432cf3329b6f1dabb66e94dcf2817f6。前次 V37 只核对成功绑定后的业务，遗漏空正文时 Spring 自动返回 Java 签名。对照确认签名的返回类型曾从 RuleDTO 改成 ImageCollectionRegionRuleVO。保留 Web 输出，在缺正文、无 cause、指定方法描述三条件同时满足时恢复旧类型名。绑定失败仍为 HTTP 200、整数 500、无 data。当前创建参数仍用 CreateCommand。试验替换输入时空请求及六种错误类型的报错均改变，未采纳。固定错误文本须另行决定。
- 两个 GET 采用能力及分页 VO，列表复用原单项装配，保留显式 null、游标、权限、时间、长整数和状态。只改变两处内部返回泛型，外部 Java 调用者的强制转换与反射未核。开发 13/13。独立业务 22/22，V37 前、N02 前和候选探针分别 8/8、3/3、8/8。真实回环 18 个 POST、6 个 GET 和 7 个独立绑定场景均与原版一致。48 份固定响应摘要及 21 份仅替换动态 ID 与时间的结果一致。无 Apifox 同版样例或外部调度验证。两版独立架构检查各 2/3，已有上游过期项相同，不涉及新指纹。

**Q 设备时间与同值排序** N01 以原 DDL、索引、八条合成记录和七条不对称扩展记录经 Controller、装配、Manager、真实 MyBatis 及分页插件回读。输入清单 50c8c4c714fbe41266493ba60b93dec229451286cc1a891e7818adda028c4fc2。原方法 6、三库 UTC 和上海各 3、SQLite HTTP 1、三库排序对照 3，共 13 个不同方法 16 个实例全部实跑。633 次 MVC 成功、9 次未登录，另有 SQLite 回环 HTTP 11 次成功、1 次未登录。以下是原行为复现。
- 注册与心跳同取 .123 毫秒，SQLite、MySQL、PostgreSQL 分别返回 3、0、1。SQLite .123456 用空格分隔时驱动读成 123456 毫秒，T 分隔则正确。回传本行两列值，8 行中 3 行漏掉自身。MySQL 原列只存到秒，PostgreSQL 的微秒尾数超出返回毫秒的闭区间。固定绝对时间在不同时区命中数不同。没有改列精度、时区或区间定义。
- 静态数据 42 组翻页有 20 组重复或漏行。每页 2 条时 MySQL 7 行只见 5 个 ID，PostgreSQL 14 行只见 12 个。仅在对照 SQL 中增加 ID 升序，12 组均完整。旧窄投影未必触发。设备 getPage 的次级排序与 SQLite 回显另待决定。

**Q 共享声明、配置和聚合边界** V56、V57 对照跟踪配置与源码，仅有自身定义。临时下游实际编译验证 BaseExcelConfig 的 null 默认值、设值 7 和反射回读。四组 16 个字符串常量可用，独立内联调用在原类不在运行路径时仍读到旧值。没有真实下游发布物、Excel 导入导出或队列绑定清单，保留公开声明，不认定无消费者。
- V58 以 Spring Boot 配置加载器在隔离环境实测五种顺序。Web 主资源优先时为 prod,repo,inte，Test 模块优先时为 dev,repo,inte，Web 测试资源优先为 dev,repo,inte,test，显式 test 时为 test，Web 在前并追加 Test 模块仍为 prod,repo,inte。Test POM 依赖 Web 且跳过发布，只有配置资源。未启动真实 Bean、访问实际数据库或证实生产误连。
- V43 核实 13 个 SIP E2E 类共 45 个源方法，44 份现有 Issue 选测只点名其中 7 个方法，无从推断 CI 其余方法的执行。聚合脚本按类证明覆盖，混合跳过仍可通过。按门禁约定另查 focused 和本轮 XML，四项校验测试均通过。V61 的 POM 只在 verify 聚合七个生产模块，无 Java 源码。隔离的合成报告逐次仅去掉一组，7/7 拒绝，完整对照接受，未执行全量覆盖。

**V21 第三轮退回** 非空全缺失和重复批删恢复 true。两轮登记竞争 30 组、另 36 组抢写均保留已提交登记，V20 前后各 35/35。新增 MySQL 缺失键预锁造成两个普通键在同一索引间隙互等。原版空库和有登记两组均成功，第三轮每组一笔死锁，故不采用。反向写登记在原触发器下失败且可能改变唯一冲突分类，不更改 V20 顺序。

**V21 通用设备写入第四轮** 七件清单 50cdf20555ddb2cfbf5258b8a5243b5b6cfe231c7f390443d5c03dbd701e9d99。通用单笔和批量增改删按登记 ID 生成完整资产键。先预检，在原业务写事务内按当前主键行和拟写键复查。按已确认范围，普通 GB 相似编号、未登记类型 3 走通用业务，真实登记与混批仍按各自原 HTTP 200 和业务码 409 提示拒绝。旧库明确缺登记表才视为没有登记，权限及列错误不可视为缺表。全缺失非空批删、重复请求保留原布尔结果。
- SQLite 先在事务中取得写保留锁。PostgreSQL 登记表共享锁及 MySQL 目标键和登记范围锁可能增加等待。仅当当前连接确为 MySQL、业务期原异常为 40001/1213、顶层事务完整回滚、线程未中断时再试整笔一次。外层事务、二次失败、未知回滚、提交及提交后异常不重放。每次均重新获取登记和生成写对象。
- 开发改前 7/7、候选 87/87。独立候选 77 个方法、87 个实例，20 份 XML，全部通过。另核三库 30 组登记交错、3 组普通 MySQL 并发新增。六入口首次遇到死锁均在回滚后重新判断。四个改删场景在重试前完成新登记，均为 409 且目标、旁行和双键未变。保留原 V20 资产先写和约束错误分类。独立 V20 对照 177 条 HTTP、另 30 组竞争或隔离级别记录与第三轮一致。尚未验证部署端隔离级别、锁权限、持续高并发及所有客户端。
- 首键即时失效异常的独立问题另验。级联绑定、录像和转发不在本授权内。仅下列两条旧登记过期，清退后组合 17/17，剩 25 条字节码和 6 条源码，累计清退 208 条共 217 次。

|审计与规则|指纹|旧 → 新|方法|
|---|---|---|---|
|V21 · SPI-01|837b15683ecf8b695964f402055dd9684c334a4a59ea7f2faaaee9b48b294825|1 → 0|DeviceController#managedOnvif(DeviceDTO)|
|V21 · SPI-01|bfa9a53fb7dfb3d780e77d1bef61c068932f511485b95b1c588d3b97de9feb7c|1 → 0|DeviceController#managedOnvifId(DeviceDTO)|

**V21 与 V41 设备缓存投递入口** 两件清单 5b6474e46081203a36e3218e94e55dd0e93fc60012b23298af1e854c9c221698。首个即时驱逐异常时，原主键与业务键均可能保留且队列为空。改为逐键处理，单键即时清理失败仍安排该键原有的延迟任务，不影响其余键。保持事务提交时机、同号去重和查询处理不变。没有单独清退项。
- 开发最初 2 项中 1 项失败，候选 3/3。独立验收复现原 7 项中 1 项失败，候选 7/7。原队列与新调用点在 SQLite、MySQL、PostgreSQL 和真实 Redis 上验证 12 次改名提交、12 次回滚及 6 次登记拒写。无故障及三键各自异常时，提交均投递三键。模拟回填后等待至少 660 毫秒，手动触发原扫描器清理三键，旁行两键均保留。调用方遇到整个缓存不可用、取缓存失败或投递同时失败时仍无法保证补偿。新队列另验。

**Q V44 目录计算和 E V59–V61 边界** 四件清单 25b42f31df878643245c6c14cf12b2926af6526323ab4bad34d3700bde076b8f。DeviceChannelManager 仍在设备锁内读快照，再在写事务中按原顺序更新、插入、处理唯一冲突和累计缺席。组装、去重和分类计算归包内 CatalogChanges。首版 record 生成两个公开 DO 访问器，独立复核拒绝新增 MGR-01。改用包内类及包内访问器，保留实际泛型，Manager 公开签名未变。二版编译检查与原版一致，没有登记新增指纹。
- 原版集成用例在同一外层测试事务中写目录后立即要求离线完成，实际锁至事务完成。调整该用例分别处理两次事件，增加受影响行数及回读断言。另用补测确认同一事务内下线返回 0，提交后两行最终离线。首次独立端口选测漏三项、二版开发初选漏离线方法，均排除。使用专属回环 6379 和显式选测后，原生产配修订测试 14/14，二版开发和独立各 16/16，独立补测另 7/7。两侧独立门禁各 2/3，共同失败为上游已识别过期项。
- V59 的独立 SQL 证据包含 500+1 分批，以及 500+2 在第二批失败，回滚后 502 行逐字段相同，列表缓存保留且锁释放。仅保留原有快照读取和写入事务分离。V60 维持实验 Bean 默认关闭、仅显式 true 装配的范围。V61 沿用七个缺组反例，不扩展至业务依赖。V43、V56–58 已独立核对，范围和结论不变。未验证外部 SIP、跨节点吞吐、生产目录完整性或全量覆盖。

**Q V41 延迟失效领取与确认** 三件清单 2b2b601c9eb173a1341ff05017797b998e3bdf0e8a6fcf64f097705542bd3759。旧实现领取即移除，执行前进程终止时两个旧值均无法接管。第一版需要额外命令及复制条件。第二版在两个节点同微秒领取同一重投成员时，迟到成功会删掉新任务，迟到失败会改变新租期。前两版均退回。
- 第三版保留原队列键、业务成员、投递延迟 500 毫秒、轮询周期 200 毫秒和每轮八批各 128 条上限。领取时在同一有序集合内暂存无双冒号的 UUID 标记，并为整批占用独立非整数到期分数。确认只处理本批仍持有的成员，重投与易主不覆盖。超期后可再领，允许幂等重复失效。队列深度观察者会暂时多见批次标记。时钟偏差、阻塞及积压可能延迟或重复失效。旧消费者先移除后执行时仍可能丢失。
- 开发和独立执行各 19 个直接方法、1 个心跳方法均通过。进程终止后原两条和标记仍在，新进程完成原两条及对照，队列归零。Redis 6 与 7 同微秒新旧结果对照通过。独立执行会话在扩展验证时中止，另一独立执行器核对同版源码、字节码、XML 及原始日志，支持组合验证。额外脚本误要求传入未来 60 秒截止时间时仍保留 9 秒后到期的普通项，该轮失败及未执行分支均排除。单独调用原版与候选公开入口各 1/1，均领取截止时间内及等于截止时间的普通项，保留超出 1 毫秒的项。未把独立复核记作再次运行。节点间时钟长期偏差、集群切换和断电未验证。
- 三版与设备改名、真实登记、异常及目录候选组合。22 个方法实跑通过，20 个管理员响应字节摘要和行记录与前轮相同。另在三库及真实 Redis 核对 12 次提交、12 次回滚、12 次延迟清理和 6 次拒写，全部与原消费端的预期结果相同。没有独立指纹可清退。

### 2026-12-14 · 5.0 首次安装复核（修复前）

**受影响的 SQLite 旧库仍禁止升级和发布。** 当前是修复前取证，未改生产、SQL、检查器、例外、API 快照或违规清单。没有可签收的第五阶段候选。下表按编号续写[原审计表](audit-map.md)，原表的证据位置、规则、风险、外部影响、目标和退出回归继续有效。另见[18 组检查能力及限制](#规则实施状态)。

- 本地 dev、origin/dev 和 GitHub dev 均为 `75f4d6ee1cac6efaf27f58b8322c581a771a88ba`。初始未暂存修改 12、删除 13、未跟踪 55，暂存 0。HEAD 有 880 个生产 Java、428 个测试 Java。二至四阶段增加 10 个测试树 Java 文件，含辅助类。未发现生产目录或 sql/ 改动。四个项目技能可读。初始状态和各路径摘要已冻结，未发现可单列的无关改动。原 review.csv 未随该提交入库，本轮以承接表、源码、清单和实测交叉核实。
- 首次安装范围包括项目指令、架构与开发文档，五个旧技能到四个新入口的迁移与 Claude 转接，governance 脚本及基线、选测策略与工作流、Web 测试依赖和探针。Web POM 仅增加测试域 ASM Tree 9.6 及专用 Redis 测试分组。独立预审发现 Claude 菜单入口指向已删除的文件，本轮单独修复链接。本轮总账及链接修正与原始 80 项分开记录。使用 gate.links 扫描项目和 Claude 技能后，57 处相对链接通过。
- [首次安装守卫](../../scripts/governance/gate.py) 的 START 与上述 SHA 相符，原点没有机器基线。无旧 target 的本地克隆叠加初始 80 项并逐文件核对，guard、full 通过。该结果仅校准首次安装。先单独复核并经授权提交治理资产，再在含基线的干净提交上跑 full 留原扫描。PR 必须核实共同祖先已包含门禁，push 使用事件 before。仅拆成本地两次提交而共同祖先仍是原点，会使生产变更无法通过首次安装保护。禁止更换锚点、混合提交检查器与业务变更或提前清退。
- GitHub 原点 [Backend regression / full](https://github.com/lunasaw/voglander/actions/runs/49204607717) 与 [GitHub CI / build](https://github.com/lunasaw/voglander/actions/runs/49207479901) 成功。新候选的远端 CI、完整 HTTP 回放、正式独立 QA、真实升级与发布均未验证。没有执行提交、推送、建 PR、合入或部署。
- 独立预审还发现 focused 命中 Java 时会额外执行架构 10、API 3，特定路径还触发生命周期。保留必需 CI，业务自验只跑关联方法。需在独立的工程变更中核清必需治理检查、重复运行与方法级回执。不得通过删检查、放宽 XML 或将技能路径一概归入纯文档来消除冲突。

### 扫描与实测

主会话负责调度、实际对账和高风险复现。Luna low 做清点、原版选测和配置核查，Sol low 做调用与隔离探针，Sol medium 分开承担并发取证和独立预审。预审执行者没有开发或代签。

本次使用 Mac、Corretto 17.0.21.1 和 Maven 3.10.2。环境清单记录 Python 3.11.15，full 日志中数据检查子进程使用 Homebrew Python 3.15，二者均满足版本要求。下文的目录均相对私有证据包 `phase5-evidence`。包内有初始 Git 状态、输入摘要、命令、时间、退出码、分组 XML、原始扫描、制品摘要及隔离探针，不提交真实报文或本机环境。复跑命令沿用[每日入口](#每日入口)和[数据库验证](data-results.md)。

|范围与证据目录|本轮结果|结论边界|
|---|---|---|
|guard、full、selftest|治理 JUnit 17/17，Python 49/49。源码 13/13，字节码 226/235，按指纹和次数与原清单相同|共 239 个指纹、248 次命中。新增、扩大、移位、减少和清退各 0。没有修复后扫描，未跑 cleared|
|full 下的契约和待审报告|420 路由、226 结构、69 码组及 12 运行探针与两份冻结文件逐字节一致。AST 待审 110，字节码待审 103|待审含线程与中断 59、测试命名 51、废弃调用 16、模板 87，未计入违规。12 个探针不能覆盖全部 HTTP、媒体或权限|
|sqlite-recheck、release|普通 4/4，严格 3/4，失败 1，均无错误或跳过。首次普通 XML 被严格组覆盖，已单独补跑并归档|普通 0 可复现丢行。严格 1 阻断。V02 方法两种结果都能通过，须读诊断输出|
|package-retry、p0-recovery|首次离线缺 javadoc 插件，使用独立缓存副本打包后 scan --jar 通过。核 86 份 SQL、28 份 JAR 资源。JAR SHA-256 为 `a031f7805298bd8207a92565a41d33e9e4429a3057c0ec77a6dc3d101d201189`|使用该 JAR 单独调用初始化器。恢复探针核对完整结构、逐表行、integrity_check 和 foreign_key_check，另核内部序列|
|locks-strict、lifecycle-strict|各选 4。锁通过 2、失败 2。生命周期通过 1、失败 3。错误和跳过均 0|隔离 Redis 进程与临时 SQLite。生命周期使用真实方法和模拟边界，V06 另用实际 SQL 验证|
|original-related|旧库和迁移 7/7，ONVIF 删除 6/6，节点条件 1/1，时间与区域 5/5。无失败、错误、跳过|前 3 组通过 focused.verify，明细见 method-audit.json。末组两个区域用例的 XML 方法名带 (Path)，选择器拒绝。人工核对 5 项全部执行，仍不放行该组|
|v11-absent-*、v11-ready-*|普通与强制各测两次。依赖不可用时两轮各选 1 跳 1，Maven 均返回 0，focused 均拒绝。Docker Redis 可用时两轮各 1/1|真实 Redis 测两节点 SSE。缺依赖的两次为负例，未记入通过数|
|v59-transaction、v09-v42-v44-ordering|真实 Redis 和 SQLite 目录事务 5/5，取消 1、喊话 2、乱序目录 3，共 6/6。两组均无错误、失败或跳过|逐方法对账，独立故障探针单列，不与 JUnit 叠加计数|

按机器清单的主批次统计，B1 为 11/19、B2 为 167/168、B3 为 61/61。按模块为 Manager 68/76、Service 51/52、Web 116/116、Integration 4/4。按规则为 ORM 145/146、MODEL 33/33、MGR 21/21、SVC 10/10、LOCK 8/16、WEB 8/8、SPI 9/9、ERR 3/3、TEST 2/2。其他模块和规则没有直接登记不代表没有风险。

### 逐项复核与接续

61 项中已完成 46、治理中 4、等待架构决策 1、等待兼容性决策 3、合理例外 3、经复核无需修复 4。主批次为 D 2、P0 1、B1 10、B2 19、B3 17、Q 9、E 3。V02、V03 随 P0 验证，保留 B1 主归属。

每项按审计号与[原证据、风险和验收方法](audit-map.md)关联。表中计数为直接登记的指纹数/命中数，横线表示无直接登记。精确成员、目标、完整指纹与退出条件用下列命令按 audit 查找，再与 full 目录同名扫描按 fingerprint、count 对账。不要用文本包含关系计数，例如首次安装时 OnvifRegistry 文本命中 15 条，含 V39 的 3 条。V19 和 V39 此后均已清退，当前查 V19 应为空。状态为待治理的项目沿用原判，仅核对已注明的范围，未声明实测的回归均待执行。

```sh
# 从本地首次安装提交复查 V19 的原始条目
git show 90ab8c365e30b49b8edeb3a640f81282d0dc8d90:scripts/governance/architecture/debt.json |
  python3 -c 'import json, sys; print(*[r for r in json.load(sys.stdin) if r["audit"] == "V19"], sep="\n")'
# 当前仍有 V17 的两个编解码条目
python3 -B scripts/governance/gate.py baseline | rg -F '"audit": "V17"'
```

|编号|主批次|指纹/次数|当前状态|业务入口、数据、事务及剩余验证|
|---|---|---:|---|---|
|V01|P0|—|已完成|同事务核实空库再建表。缺哨兵拒启，用户 2→2、设备 1→1。独立严格检查 4/4，正式候选待放行|
|V02|B1|—|已完成|按打包结构、迁移历史及对象归属预检。等量替表、缺列、索引冲突、未知版本均拒启|
|V03|B1|—|已完成|残空表拒启，核对历史行与角色关联、失败回滚、健康备份恢复和两次启动。独立验收已复测预发布库升级后再受损|
|V04|B1|0/0|已完成|原 8/16。角色、菜单、部门、通道的成对写入与删除改持令牌。未获得不释放，事务完成后按令牌解锁，不删除继任者|
|V05|B1|—|已完成|三个用户角色入口锁归外层事务，提交后失效，回滚保留缓存。已验真实竞争及回读|
|V06|B1|—|已完成|删除前核实实际 Wrapper。空对象、仅 id、仅 hookEnabled 拒绝且零查询零写。有效筛选、混传、false、零匹配、双键缓存通过|
|V07|B1|—|已完成|停止结果未知返回 false 并保留在线状态和代理 key。显式标记、节点缺失和禁用、空结果、异常、幂等路径见本地验收|
|V08|B1|—|已完成|状态更新先保存配置，随后返回启停结果。按批准差异验证配置、在线值、key 及动作次数，无隐式重试|
|V09|B1|0/0|已完成|原 3/3。取消归 BizTaskManager 单任务事务和 BizTaskMapper。扫描后状态变化、运行中保护、计数版本、前项提交与后项回滚均已验|
|V10|B1|—|已完成|同一锁内完整构造后发布。读写竞争、替换对象身份和置空重建通过，无真实信令|
|V11|B1|—|已完成|强制模式缺依赖断言失败，默认依赖跳过仍被选测拒绝。可用时 Redis 7/7、PostgreSQL 1/1，独立复核三种 Redis 路径|
|V12|Q|—|等待兼容性决策|确认首播及复用在 Redis 部分写入时泄漏。补偿及 ready 发布时机待决|
|V13|Q|—|等待兼容性决策|确认在线代理删行后仍拉流，三入口的远端确认和部分失败响应待决|
|V14|B2|0/0|已完成|原 21 条公开持久化签名已清退。仓内调用和绑定已复核，仓外 Manager 二进制未保证兼容|
|V15|B2|—|已完成|1、50 行 SQL 数从 4、102 变为 4、4。1001 行为 24 条，三库实测，保留有效角色、停用与缺失关联、重复项和空列表|
|V16|B2|—|已完成|DTO 经代理读缓存，事务内查库，提交后按两类键清理。独立复验阻塞查询、写入、超时和回滚。双删窗口外的首次慢读可能不填缓存|
|V17|B2|2/2|治理中|已清退 19 条 ORM-01。原编解码的两个 MODEL-01 指纹保留，严格拒绝与空字段有差异。B3 复核确认读写取决于注入配置，保留原严格及宽松行为|
|V18|B2|—|已完成|两重载沿用旧业务键、序列化和租期，独立令牌和事务完成释放通过实测。仓内搜索未见外部调用或按名注入，保留 Bean 与公共签名|
|V19|B2|0/0|已完成|原 12/12。登记、资产和可选信任表已归位，提交清理双键，回滚保留。已补缺资产仍有缓存及异协议同编号两个场景|
|V20|B3|—|已完成|手工新增与编辑只将实际重复映射为原重复提示，非重复约束失败 500。三库及 PostgreSQL 同表异址触发器和两种隔离级别已验|
|V21|B3|0/0|已完成|六个写入口只保护真实登记。原资产和目标键均在写事务内复查，未登记类型 3 仍可管理。MySQL 仅在整笔死锁回滚已确认时重试一次|
|V22|B3|0/0|已完成|B2 的四条 ORM 及 B3 的四条查询绑定均已验。单查和列表解析扩展，分页和计数用原文，独立三库回读相同|
|V23|B2|0/0|已完成|原 2/2。总览按上报时间和 ID 取点，地图回查只按接收时间截至。三库及两个时区复核，保留已登记设备、500 行限制和旧示例语义|
|V24|B3|0/0|已完成|全局兜底和日志切面统一未识别异常提示。设备请求解析保留 JSONException 捕获，原五类拒绝消息、鉴权、已知业务和断连已复验|
|V25|B3|—|等待架构决策|末次写入已核节点和行，仍无法区分同号同秒重建。MySQL Manager 和 SQLite 默认时间均复现，冻结候选|
|V26|B2|0/0|已完成|原 2/2。目录与旧绑定语义不变。版本竞争、拒绝、清空及历史回读通过，含两个事务回滚后的集成场景|
|V27|B2|0/0|已完成|原 1/1。视觉输入保持接收与上报两个时间条件。三库验证位置、坐标异常、同时间点选择与 GCJ02 限制|
|V28|B2|2/2|治理中|已清退 3 条共 4 次。事件、游标和 outbox 写入已归 Manager。按用户决定保留归档依赖的 query 和 write|
|V29|B3|3/3|治理中|保留严格读取器和历史事件摘要。新增短指数 1E-1000 接受、1E-1001 拒绝，独立复验通过。任务摘要另归 P3-01|
|V30|B3|0/0|已完成|媒体协议默认不允许回放，GB 显式支持。两个回放入口的 JDK 代理、仅直播及未知协议分别验收|
|V31|B3|—|已完成|等待中断先取消未完成的确认，再清理并恢复中断标志。两种竞争顺序和失败补偿已验|
|V32|B3|—|治理中|席位和租约已拆并独立验收。保持 Java 异常、单锁信令和时序，待决部分未合入|
|V33|B3|0/0|已完成|关停拒绝新投递，跟踪已放行的生产者，按分片顺序消费并限时退出。旧实现三处反例及关闭失效负对照均已验|
|V34|B3|0/0|已完成|通道 Manager 统一走装配器。兼容旧写入的 null 文本与原始扩展字段，保留旧 Java 转换方法。三库及独立 HTTP 对照通过|
|V35|D|—|已完成|文档区分 POM、运行调用、SPI 和模型。full 的反向依赖与合法调用夹具通过，仅结文档原项|
|V36|B2|0/0|已完成|原 4/4。拉流显式谓词和同步分页已验。事务提交后按主键与新旧业务键失效，回滚时无失效和延迟任务|
|V37|B3|—|已完成|创建、详情、禁用的 Web 响应及 N02 能力与列表输出已复核。补齐空正文提示的兼容处理。创建入参保留|
|V38|B3|0/0|已完成|四项均用 Web 请求条件。删除条件不可读的固定提示与断连判定单独复验，绑定后的无效条件保留 V06 拒绝|
|V39|B2|0/0|已完成|原 8/8。规则与信任记录归仓储，替换加入既有事务，直接调用第二写失败保留原记录。三库对照历史密文、竞争和异常映射|
|V40|B2|0/0|已完成|上传槽位和票据的六处 SQL 已归仓储。并发限额、过期拒绝和接收失败补偿均与原版对照|
|V41|Q|—|已完成|同一有序集合内按批领取、完成后确认，保留同键重投和过期接管。进程中断与同刻迟到确认已独立核对。旧消费者崩溃仍有窗口|
|V42|Q|—|等待兼容性决策|三轮双通道回环复现慢信令拖延第一路，调整时序待决|
|V43|Q|—|经复核无需修复|聚合按类核对并单列跳过。按规则另以 focused 和本轮 XML 核对方法实例。聚合结果本身不能保证无漏跑|
|V44|Q|—|已完成|目录去重、增改分类及缺席计算提取为包内类，保留写事务、锁和冲突顺序。已验 500+2 缺席批次失败全回滚及离线重试|
|V45|B2|0/0|已完成|原 3/3。两项开关、历史回退、默认值、授权及版本写入已核对，保留 SQLite 首次争用 503 与旧版本 409 的区别|
|V46|B3|0/0|已完成|视觉事件 SSE 局部使用 FastJSON2。特殊字符、重连、空窗口、失败和历史行独立核实，四个 HTTP 窗口字节相同|
|V47|B2|—|已完成|双参数重载以参数 ID 为准。三库目标与回滚已验。MySQL 只调整一列映射，删除保护及停删同 ID 另行验收|
|V48|B3|—|已完成|本地图片存储测试原样迁到 Web。开发与独立复核迁移前后均只发现 7 个方法并全部通过|
|V49|B2|—|已完成|取消时不再重试，恢复中断位。独立确认迟到写入被拒绝，已有同值锁完整，后继可立即获取。网络断连后应答丢失未覆盖|
|V50|D|—|已完成|测试规范已链接 Web 测试树 UniqueKeyFactory，文件、包和链接核实，仅结文档原项|
|V51|B3|—|已完成|告警确认沿用原始 Map 绑定并转换为 AlarmAckReq，进入 Manager 前校验。独立对照 32 组 HTTP 响应字节和 SQLite 状态一致|
|V52|B3|0/0|已完成|对端登记的代次判断归 Manager，写入及回读归 Repository。三库旧行重放、并发、授权和异常映射逐项一致|
|V53|B2|0/0|已完成|原 3/3。三方言竞争、陈旧版本拒绝、存储故障和实例重建回读通过，保留网络部署上限及状态码|
|V54|B2|0/0|已完成|版本登记和状态切换的五处 SQL 已归仓储。三库核对同请求回读、跨站点隔离及修订冲突|
|V55|B2|0/0|已完成|原 8/8。保留显式开关和两个历史标记。唯一标记先写，与各阶段数据同事务，三库竞争、故障注入、重启和历史回读通过|
|V56|Q|—|经复核无需修复|可被下游编译、反射读写。缺实际外部消费者清单，不以仓内单点为由清退共享类|
|V57|Q|—|经复核无需修复|四组 16 个常量可被外部使用，移除类后部分内联值仍可读，不改部署约定|
|V58|Q|—|经复核无需修复|同名配置确实受 classpath 顺序影响。无 Test 模块启动类或实际误连依据，保留旧值和隔离验证约束|
|V59|E|—|合理例外|doBatchUpsertWithStatus 在写事务前读快照，目录提交、回滚、锁、冲突和乱序见 E|
|V60|E|—|合理例外|LabMediaPushService 仅显式 true 装配，开关矩阵通过，不扩展至其他实验入口|
|V61|E|—|合理例外|coverage-report 仅聚合七模块。POM 结构和缺组反例通过，未跑全量覆盖|

状态另保留“治理中”和“经复核无需修复”。Q 中的触发条件即使在探针中成立，仍须独立复核影响和反证后再改原判。已取得本地基准和首批 Check 确认。V01 连同 V02、V03 之后，按 B1 → B2（含 ONVIF）→ B3 → Q → E 推进。以下各项均为修复前证据。

### 5.1 SQLite 数据保护（原始故障）

- 触发链为 `SqliteSchemaInitializer#initSchemaIfEmpty` 默认启用 → SQLite 缺 `tb_cascade_channel` → 运行打包的全量脚本。脚本对设备、用户等表先 DROP，再创建和导入种子。该通道表后仍有业务表，不能用作初始化完成标志。当前 21/26 表下限不能证明结构正确。
- `diagnoseMissingSentinel` 实测用户 2→1、设备 1→0。独立 JAR 探针用有角色关联的用户和设备建立健康库，在故障发生前执行 VACUUM INTO。缺哨兵时用户、设备和关联行改变。缺 tb_dept、等量替表、缺 tb_user.email、缺唯一索引、同名普通索引冒充唯一索引均未拒启。缺任务关键索引能拒启，保留该正例。普通诊断从损坏后备份恢复两表，与本次健康备份演练分别计证。
- 上述 7 个副本分别从同一健康备份恢复到**新文件**，先校验副本 SHA-256，再启动两次。结构、37 张业务表逐行结果及迁移历史一致，完整性和外键检查正常。另查出内部 `sqlite_sequence` 的 tb_role_menu 由 99→110→121。图像迁移重放含 INSERT OR IGNORE，需单列核对序列消耗，不声称全库逐字节幂等。证据见 p0-recovery 的 HistoricalRows.java 和 run.log。仅使用临时合成数据，未观测线上损失。
- 已确认停用的旧行为是残留空表亦可能自动重建。仅确认空库时全量初始化。已知旧版按原顺序增量，保留历史 export 显式授权、预发布图像结构补齐、级联票据和开关。非空未知版本或必需结构缺失时在业务写入前拒启并报差异，不自动删表。拒启后保留原库，先在新副本核验备份、版本和业务关联，再决定恢复或补迁移。禁止用仍有重建风险的版本直接重启损坏库。
- 退出前补齐按版本的表、列、索引和约束检查，分阶段失败、恢复后重启、重复升级、初始化开关的缺省、开启、关闭和非法值、非 SQLite 跳过及独立 Bean 启动顺序。按[DB-01](data-rules.md#db-01-初始化升级与数据保留)核真实制品与受影响版本。当前发布探针仅断言两表的行变化，不能独自证明 V02/V03。检查器若需增强，要独立于生产候选评审，保留原断言。

### 5.2 至 5.5 关键行为与兼容决策

|入口与调用方|原行为和证据|已确认的变更边界及风险|
|---|---|---|
|V06 节点管理端 DELETE `/api/v1/mediaNode/deleteByCondition`|v06-original 用真实 Controller 方法、Manager、MyBatis 和双节点临时 SQLite。空对象、仅 id、仅 hookEnabled 均删除两行并回成功计数。serverId 只删目标，未命中删 0。id 和 serverId 混传以 serverId 为准。手动预热键的去留与行一致|无有效谓词时在查询前拒绝，HTTP 200 下 code 0 及成功计数改为已有 code 500 错误包，无 data，不写库或清缓存。保留有效筛选和混传语义。依赖空条件批删的调用方将收到拒绝|
|V07 推流管理端 POST `/api/v1/push-proxy/stop/{id}`|节点缺失、ZLM 返回 null、无 data 和成功对照均返回 true。包装器抛异常时返回 false。五例均从在线写成离线，配置仍启用，代理 key 未变|结果未知时 data 由 true 变 false，异常仍为 false，均保留原在线值及代理 key。维持 HTTP 200、code 0。调用方的停止确认和状态回读会变。需查证明确已不存在的响应及重试，另核删除路径|
|V08 推流管理端 PUT `/api/v1/push-proxy/updateStatus/{id}?status=`|节点缺失、节点禁用或创建返回 null 时仍返回 true，配置已启用但仍离线，成功对照上线并更新 key。停流抛异常仍返回 true，写禁用和离线。status=2 同样走停流并写 2|data 同时确认配置与动作，动作失败则 true 变 false。仍保存配置，不新增自动重试，保留 HTTP 200、code 0。只关心配置写入的调用方可能误判，需按读取入口核实|

V07、V08 的 v07-v08-original 另跑 13 个独立 MockMvc 场景，经实际 Controller、业务 Service、Manager 和 MyBatis 回读隔离 SQLite。节点和 ZLM 使用替身。以上未改绑定、响应、权限及错误处理。未验证 JWT 拦截、线上消费者、完整 HTTP 字节、数据库写入失败或真实媒体状态。其余标为等待兼容性决策的项目在对应批次核清实际调用者、旧新值和回退边界，未批准前冻结对外差异。

- V10 的 concurrency 探针在 ID 已赋值时暂停初始化，第二线程读到空 IP、端口 0、未填标签。并发 setter 替换后原初始化继续，改写替换对象的端口、hostAddress、From 标签、transport 和 agent，原替换 IP 保留，最终与 hostAddress 不一致。真实信令和自然触发率未测。B1 还需逐条核对 V04 的锁令牌和 V05 的外层事务完成时机，确保异常与回滚均可释放且不误删。
- V19 的 onvif-original 使用临时 SQLite、实际登记事务代理、MyBatis 查询和独立 Spring 缓存。新增后按设备编号读 First，编辑后登记、资产和按主键直读为 Second，getDtoByDeviceId 仍读 First。删除后直读空，业务键仍为 First，显式驱逐后为空。主键项仅手动预热，getDeviceDTOById 未自动写或读该键。重复登记和缺关联均抛 409，缺关联时登记修改回滚。目标信任已删、孤儿保留、重复删 404。旧库相似表和触发器回滚另见 OnvifRegistryDeleteTest。未验实际 Redis TTL、并发回填、示例历史、真实设备和 HTTP。
- B2 先将登记与资产、信任的同库事务归 Manager，SQL 归 Repository，复用 DeviceManager 的键生成与清理逻辑，参照 DeviceChannelManager 的 afterCommit 回调。DeviceManager.clearCache 本身立即驱逐。覆盖新旧业务键、主键和回滚状态，不能把人工放入的键说成已命中。V20 错误分类与 V21 前缀拒绝另案，不能顺带改变。按[19 个 JDBC 文件分类](data-rules.md#生产源码-jdbctemplate-清单)逐域治理，含非 JdbcTemplate 调用。
- Apifox 的 Voglander 主分支已只读核对 V06–V08、设备 getPage、区域规则五个端点和 ONVIF 设备五个端点，共 14 条定义。此范围内响应示例、按端点查询的调试用例和自动化用例均未返回记录。未据此断言场景套件为空。私有 apifox-inventory.json 记录接口 ID 及查询范围。缺同版脱敏双副本、摘要与拒绝场景，旧输入仅供复现。未写 Apifox 或本地 JSON Mock。

### 5.6 疑似项与补充观察

|编号与证据|触发、对照与下一步|
|---|---|
|V12 · q-media|首播就绪后对会话写入、增引用、续约、移除待回收标记分别抛错。四处均释放预留与锁，未观察到 terminate、移除会话或失败标记。首处重试重新建流，后两处重试模拟引用达 2。建流本身失败则有收尾。需实测 Redis 部分成功、RTP/BYE、占位行和回收|
|V13 · q-media|混合批删清本地两条和缓存，无远端调用。单删在线项先调用远端，返回失败对象仍删，抛异常则保留，离线无 key 不调用远端。模拟边界不足以证明实际远端残留，需复验超时映射与在线批删约定|
|V41 · concurrency|实际 Redis Lua 领取两条后，在首次驱逐前终止领取进程。第二 JVM 能处理新项，原批两项仍陈旧且队列为空。普通异常可重试，旧请求重排不会覆盖同键新到期时间。生产 TTL 与可接受陈旧窗口未测|
|V42 · q-talk|单通道对照、双通道慢 INVITE、双通道慢 BYE 各三轮，合成音频经本机回环 UDP。正常帧间隔 20.45–27.25 ms，第二路模拟 INVITE 或 BYE 阻塞约 180 ms 时第一路间隔增至 181.37–185.14 ms。十帧最终连续，显式停止后端口可复用。真实 SIP、迟到应答及自然超时未验|
|V43 · v43|合成 XML 下聚合器接受同类一过一跳，拒绝空报告和漏模块。focused 拒绝跳过及漏选。前者只说明类级覆盖，未据此放行任何实际方法|
|V44、V56、V57|目录事务和乱序正例限制拆分边界。类体量不能证明应拆。共享类型缺下游制品、反射、内联常量与部署绑定证据，不退役|
|V58 · v58|Web 主资源、Test 模块资源前置、Web 测试资源前置三种顺序分别读到 prod,repo,inte、dev,repo,inte、dev,repo,inte,test。仅核资源优先级和声明，未加载整套 Spring 环境或连接数据源|
|N01 · dialect-n01、original-related|DeviceManager#applySqliteTimeRange 的 SQLite 三个 Java 边界例实跑。三方言原列定义下两列同测，.123 同毫秒 SQLite 命中 3、PostgreSQL 命中 1、MySQL DATETIME(0) 命中 0。单侧空界及同值四页已取证，页内顺序有差异。SQL 字面量不能代替三方言 Java 绑定和时区验证，B2 待验证|
|N02 · full、original-related、n02-read|区域规则 capabilities/create/list 绑定内部 Capabilities、CreateCommand、RulePage。默认 limit=50，实跑列表及匿名、越权、缺项探针。原例另验创建、重启、幂等、冲突、拒绝无写入与禁用回读。独立 MockMvc 读探针接真实 Service 和临时 SQLite，鉴权替身下 capabilities 返回 200、401、403。limit 越界和非法游标返回 400，规则行数 0→0。V37-missing 依赖模拟 Service 为 /missing 生成 404，真实 Service 对相同非法 ID 返回 400，合法但缺失的 ID 才返回 404。保留原快照，另审探针覆盖。缺 Apifox 同版输入及有效方法回执，B3 待验证|

### 5.7 例外和额外指纹

[精确例外](../../scripts/governance/exceptions.json)维持不变。V59 仅限目录快照与写事务分离，锁顺序、快照或写入范围有变时复验。V60 仅限显式开启的实验推流 Bean，配置键、默认值、数据源或启动副作用变更即重审。V61 仅限 verify 聚合七组，模块集合、阶段或业务代码变化即重审。P3-E1 唯一例外是 SSE 测试桥访问 Spring 包级初始化所需的包声明，包、桥接入口或 Spring 版本变化即重审，类内调用无豁免。

除 V 号外，下列项目的初始计数已包含在 239/248 内。成员和规则以清单为准，[字节码复核](architecture-results.md)列出涉及的类。

|编号|批次与指纹/次数|风险及验收方向|
|---|---|---|
|P3-01|B3 原 18/18，余 16/16|任务摘要两条归位。其余八处读取约束、尾随、深度和历史行为不同，保留复核|
|P3-02|B2 2/2|已清退 14 条。用户选择保留归档 eventMatches，连同 row 和 V28 中相依的 query、write 留待复审|
|P3-03|B2 0/0|原 48/48。拉流 10、管理员初始化 17、用户角色及部门 16、通道 1、设备 3、区域节点 1 已清退|
|P3-04|B2 0/0|通道单条及列表复用显式等值，核对 11 列绑定、空值和零值|
|P3-S1|B3 6/6|级联通道绑定与录像、信令路由已分别复现相似标识误判。与 V21 的通用管理分开等待决策|
|P3-S2|B3 0/0|原 1/1。与 V24 同批验证未知异常和原有专用提示，已清退|
|P3-S3|B3 0/0|初始 1/1，已完成。设备活性未命中应保持目标缺失且旁行整行不变，误写和误插负对照已验|

每次推进在原行更新状态和证据，保留原审计判定。记录候选 SHA、执行器、场景、逐指纹旧新次数、回滚条件、复核和授权。缺实际失败、拒绝回读或可信基准时不得清退。第六阶段建议把经验证的故障用例纳入对应选测，并让必需检查持续核对候选、方法和制品的同版证据。
