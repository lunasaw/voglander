# 第三阶段工程门禁使用与验收

**V01 仍阻断受影响的 SQLite 旧库发布。** 普通检查退出 0 只能说明本次所选检查通过。发布前必须独立执行 `release`，保留退出状态、制品摘要、备份和恢复记录。仓库没有统一控制所有生产发布的入口，本次未更改分支保护或实际部署。

[18 组规则](gates.md) · [历史判定](audit-map.md) · [按方法选择参考](references.md) · [架构记录](architecture-results.md) · [接口记录](api-results.md) · [数据和锁记录](data-results.md)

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

## 规则实施状态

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

[编译后清单](../../scripts/governance/architecture/debt.json) 226 个指纹、235 次命中，[语法树清单](../../scripts/governance/source-debt.json) 13 个指纹、13 次命中。合计 **239 个指纹、248 次命中**，表示命中位置与次数，不等价于缺陷数。行号不入指纹。JDK 语法树的标准打印及 ASM 规范化指令、描述符、类名、相对路径和目标共同区分位置。相同指纹按数量比较，移动不能抵扣，减少也要求同步清退。

1. 在干净基准运行 full，查看当前分支差异。输出位于 voglander-web/target 的 source-scan.json、architecture-scan.json、api-contract.json 及 api-runtime.json。只可人工删除已消失的违规条目或调低对应 count，保留其余字段。复跑 cleared 与受影响行为测试。旧项重新引入会超过新基准。
2. 新发现项先保存候选与证据。review-candidates.json 列出 AST 报告，architecture-review.json 列出废弃及模板调用位置。当前报告含 59 个线程与中断观察、51 个既有非标准测试文件中的方法、16 项废弃调用和 87 项模板审查信号。相同方法体仅报告至少 8 句、标准打印不少于 300 字符的重复。报告不授予豁免。未见有效筛选的可疑调用需补 SQL 或真实 Wrapper 证据。
3. 初次新增项 P3-01 至 P3-04 见[编译后复核](architecture-results.md)。另核实 P3-S1 级联路由和通道校验六处设备前缀分支，P3-S2 ControllerExceptionLogAspect 一处直接返回运行时异常消息，P3-S3 DeviceManagerLivenessTest 一处恒真断言。仅登记直接结构事实。V21、V24、V33 的原位置沿用原号。历史治理保留旧调用者语义并按 B3 清退。
4. [例外表](../../scripts/governance/exceptions.json) 记录 V59/V60/V61 与 P3-E1 测试桥的精确包声明。桥接包用于访问 Spring 包级 API。仅允许已登记声明，不豁免类中调用。例外和运行摘要不允许普通业务修改，独立治理需先评审变更理由和边界。不得用自动刷新扩大基线。
5. API 以外部形状比较，新增兼容项按[登记步骤](api-results.md)连同生成清单提交。旧版检查器仍比原基准，删除路径、字段、变类型、认证或默认值等不能靠同步替换快照消失。遇到真正的对外变更需单列旧值、新值、影响和明确决策。

## 证据与复核

- reports --record 私有路径 在干净候选核 sha、startedNs（本次运行前采集的 Unix 纳秒）、reports（独立 XML 目录）及 tests（完整类名#方法名到正整数次数）。外部记录须来自可信执行器。CI 原选测仍拒绝已有目录，逐方法经 [focused.verify](../../scripts/backend-regression/focused.py) 核对。当轮治理方法删除对应旧报告，核新报告时间和用例，禁止将其他测试实跑数字补入。
- evidence --record 私有路径 要求 sha、qaSha 均为当前完整 HEAD，developer 与 qa 不同，checkRecord、qaRecord、scope、executor 非空，result 为 passed，apiAffected 为布尔。涉及 API 时 scenarios 逐项包含 project、branch、endpoint、case、scenario、version、frontend、backend、sha256。两个相对路径从记录目录解析，必须是独立文件且原字节摘要相等。私有记录不入仓。真实接口 JSON 仅由 Apifox 维护。
- 交叉审查见[入口与数据](review-gate.md)、[API](review-api.md)、[字节码](review-boundary.md)。本轮针对未提交工作区，无新的候选提交、远端 CI、外部独立 QA 回执或部署批准。未推送、创建 PR 或部署。

## 实测记录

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

## 下一阶段

- 项目 Skill 优先实现影响范围与选测提示、基线差异解释、Apifox 双副本校验和证据归档。调用现有入口并展示具体 XML 与失败指纹，禁止自动改清单、补造签字或批准发布。
- P0 单独治理 V01，先补缺表保留、备份恢复和方言证据。B1 按 V02–V11 的正常与故障路径回读，锁和危险删除以严格模式为退出条件。B2 逐域下沉持久化，先冻结查询、事务和缓存行为。B3 逐端点核外部消费者及原始报文字节。Q 保留疑似判断直到可复现或证伪，E 按例外事件复审。
- 业务重构开工前记录候选与基准 SHA、依赖版本、消费者、受影响路由与状态、同版脱敏场景、隔离环境、回滚条件和负责人。缺少同版输入、目标环境实测或审批时明确阻塞该项，不能以静态清单充作运行成功。
