# 后端回归

新需求先按[共享契约流程](../../docs/development/apifox-contract.md)定版。运行 `python3 -B scripts/backend-regression/shared_contract.py` 离线核对已安装的共享快照。契约一致性和实际接口行为分别验证。

## 日常 dev 选测

小 Bug 每次只跑关联测试。按[验收门控](../../docs/development/workflow.md#5-阶段五验收门控)先登记原失败、影响范围、直接依赖和选例理由。开发、独立 QA、返修、提交、PR 与合入 `dev` 保持同一业务范围。测试缺失先补用例，影响变化只补新增项。天眼工作台和视觉任务业务继续暂缓，不计通过。

`Backend regression / full` 与 `GitHub CI / build` 保留原检查名。两者在指向 `dev` 的 PR 上检出事件的完整 head SHA，按目标分支与 head 的共同祖先比较。推送至 `dev` 时前者比较事件的 before 和 after。只读取本次变更的选测清单，不解析 PR 标题、评论或命令。按路径触发的其他必需检查仍保留。

| 变更 | 检查 |
| --- | --- |
| 仅文档 | 核对差异和空白。开发和 QA 另核对说明、链接与示例。 |
| 项目 Skill 和协作入口 | 只修改 `scope.py` 的 `SKILL_DOCS` 明列的现有指南时，按 policy 验选测器和项目链接。仅 `SKILL_ENTRIES` 中 `contract-collaboration` 和 `voglander-workflow` 的 `SKILL.md` 允许首次加入，须为普通、不可执行的 UTF-8 文件。可同时修改文档与已登记的检查器。其他新建项、删除、链接替换、脚本和混合业务差异均不能按指南放行。 |
| 选测规则或上述两份工作流 | 运行 `python3 -B scripts/backend-regression/test_scope.py -v`。混合改动另验清单。 |
| 日常 Java、Mapper 小改动 | `full` 依清单按环境合并去重，执行指定方法。`build` 复核相同选例，保留跳过测试的编译打包，不重复执行方法。 |
| 独立验收资产 | `full` 只执行指定的离线检查，`build` 仍编译打包。私有业务场景由开发与 QA 各自在隔离环境运行并单独交验。 |
| 未映射的小改动（如单个 SQL 或配置文件） | 明确失败，先补充受控选择器和关联测试，禁止用无关方法或自动全量替代。 |
| 较大代码改动、首次创建分支 | 保留原检查。较大改动携带不适用的选测清单时阻断。 |

### 随修复提交选测清单

文件位于 `.github/backend-tests/<Issue号>.json`，参见[实际清单](../../.github/backend-tests/324.json)。每次修复都要新增或更新对应清单。复用历史方法时更新本次文件范围和原因。适用范围内缺少清单、空选、漏列、错列、重复字段、路径越界或未知字段均阻断。

- `files` 为相对仓库根目录的路径数组。所有本次清单的并集必须恰好覆盖改动，删除和重命名旧路径也计入。排除选测清单、上述两份工作流、同目录的 `scope.py`、`focused.py`、`test_scope.py` 和文档。文档限根目录的 `README.md`、`STARTUP.md`、`AGENTS.md`、`CLAUDE.md`、`deploy/single-site/VISION-RUNTIME.md` 及 `docs/`、`api/`、`scripts/backend-regression/` 下的 Markdown。
- `reason` 简述关联行为和选择理由。审阅时逐项核对 Issue、改动方法、关联测试、依赖条件和私有场景证据。路径检查不能判断业务断言是否充分。
- `tests` 为完整包名加 `测试类#方法名` 的非空数组，每个方法单列。只接受 `voglander-web/src/test/java/io/github/lunasaw/voglander/` 中的 `*Test`、`*Tests` 或 `*IT`。变更的测试类要有对应选择。禁止通配符、参数和命令。支持现有生产模块的 Java 源码、Repository 的 `mapper/*Mapper.xml` 及 Web Java 测试。生产源码、Mapper 和常规测试类合计至多 12 个文件、1000 行增删可使用选测，超限按原检查处理。
- 参数化或重复方法在 `counts` 对象中以完整的 `测试类#方法名` 为键，正整数预期调用次数为值。只允许引用本清单的 `tests`。普通方法默认各执行一次。例如三个方法中有一个含两个参数样本，就为该方法登记 2，每个环境必须实跑三个方法、四次用例，序号完整且不重复。
- 可选 `fixture` 为单个环境名或不重复的环境名数组，每个环境执行该清单的全部方法。`default` 使用默认测试配置。`redis` 使用隔离 Redis 7.2.11，关闭模拟，选库 15。`postgres` 使用临时 PostgreSQL 16 初建库，`postgres-regional` 另应用区域迁移。只在一次性 CI 主机使用回环端口，临时数据库凭据每次生成，仅用环境变量传递。其他依赖和数据库方言另在私有隔离环境留证。
- 验收脚本使用 `assets` 数组，每项为 `TestClass.test_method`。必须同时提交并在 `files` 中列出固定的 `scripts/backend-regression/test_issue_<Issue号>.py`。只写无需私有凭据或导出文件的关联 unittest。可登记同目录树下的 Python、Shell、JavaScript、JSON、XML、CSV 和 Java 验收文件，另允许本目录的 `Dockerfile`。根目录的 `generate-coverage-report.sh` 仅允许原位文本修改，须同批更新对应的离线检查。只有独立资产及依赖私有输入的 Web 测试辅助类和 `*IT` 可省略 `tests` 和 `fixture`。生产代码及常规测试类仍须选 JUnit 方法。离线检查不能作为业务通过证据。

- SIP 版本升级可用 `assets` 选测。根 `pom.xml` 中只有 `gb28181-proxy.version` 和 `sip-gateway.version` 两个属性可变，升级前后均须同版且为三段数字。国标本地构建脚本只登记 `scripts/build-gb-local.sh`、`scripts/gb-local.py` 和 `scripts/test_gb_local.py`。上述改动都须配套更新离线检查。

`VisionPipelineMpsChainTest` 依赖 Apple MPS、真实媒体与私有 Redis。修改该套件时需同时修改并选中 `VisionPipelineContractTest#administratorControlsAndReviewsAcrossOwners` 进行进程内权限验证，保留 MPS 环境开关。真实媒体验收结果单列。

在干净检出目录用 Python 3.10+ 预览提交后的选择。以下命令只核对范围，不执行测试。

```sh
python3 -B scripts/backend-regression/scope.py plan pull_request "$(git rev-parse origin/dev)" "$(git rev-parse HEAD)"
```

本地按清单在隔离环境准备依赖，再将所选方法以逗号连接传给 Maven 的 `-Dtest`，示例见[测试指南](../../docs/development/testing/README.md)。`-Dsurefire.failIfNoSpecifiedTests=false` 允许上游无测试。CI 只认本轮 Web 模块新生成的 Surefire XML，逐项核对方法集合和实跑数。Maven 失败、空选、漏跑、额外方法、错误、跳过和旧报告均阻断。GitHub 仅输出脱敏指标。独立 QA 仍需核对候选 SHA、同摘要输入、权限和状态回读。

## 完整回归

手动触发 `Backend regression` 运行原有完整流程。非日常变更如需在 PR 和合入 `dev` 时明确执行完整回归，可提交唯一一份清单，仅包含 `full`（布尔值 true）、准确的 `files` 和 `reason`。小 Bug 不使用这个入口。其他分支的 GitHub CI 沿用原专项和打包。以下命令仅适用于明确的完整回归范围。运行器不接收远程站点地址。Docker 中仅使用回环网络和临时数据，外部设备及供应商用合成依赖替代。

### 检查范围

- 根目录的 generate-coverage-report.sh 运行一次 Maven clean verify，检查 Surefire 结果和七个生产模块的 JaCoCo 行、分支统计。聚合口径沿用父 POM 的排除项。未满足外部依赖而跳过的测试单列。JaCoCo 仅测 Maven 测试 JVM，独立 JAR 场景不计入。
- CI、覆盖率检查、Mac 演示和单站点镜像由 Maven 直接解析根 POM 中的正式 SIP 依赖。CI 使用本轮运行器独立仓库，不再检出或编译 SIP 源码。
- `runtime.json` 固定两组开关及方法、路径、配置归属。`inventory.py` 先核对整份清单的 SHA-256 和条数，再用正式启动脚本逐组比对 Spring 注册集合。两组都保留内置 ZLM 设置的 GET、PUT。注册表核验只证明入口存在。
- `RuntimeRoutesHttpTest` 在随机端口核验 33 条 HTTP 探针，包括两个监控 GET。[DeviceExportContractTest](../../voglander-web/src/test/java/io/github/lunasaw/voglander/service/task/DeviceExportContractTest.java) 用同版 Apifox 样例在进程内验证两条导出路由。汇总单独核对 32 个成功实例、报告与构建产物摘要，拒绝缺失、失败、重试、跳过或额外实例。
- 回放启用 business、media、cloud 和 onvif-repro 共 12 个场景，加上地图 4 个、异常 2 个，合计 325 次请求、981 条断言。已退役的协议实验室套件不计入。HTTP 探针和导出用例单独留证。
- GitHub 只上传汇总、路由状态、覆盖率文件。测试输出目录可能含运行时凭证，禁止提交或整包上传。不要指向现役站点或复用已有数据库。

### 路由清单的独立审查

| 已审版本 | backend | default-backend | 去重 |
| --- | ---: | ---: | ---: |
| 原清单 | 442 | 401 | 444 |
| #570 增加插件编排的 8 条路由 | 450 | 409 | 452 |

[检查器](inventory.py) 对完整 JSON 的对象键和每条路由的配置列表排序，以紧凑 JSON 的 UTF-8 字节计算摘要。只允许匹配其中一份已审清单，实际注册必须与检出的该版逐组相等。缺项、多项或同数替换均失败。[离线检查](test_issue_570.py) 从已锁定的 Apifox 目录重建差异，不启动服务。

后续变更先对照 Controller、配置条件和冻结契约审查完整差异，按上述规则重算摘要及两组数量。按 FLOW-01 单独提交检查器、两版离线用例和选测清单，保留当前版本，清理过渡结束的旧版本。检查器合入后，业务 PR 再更新 `runtime.json` 并核对业务测试证据。

### 本地完整复验

从干净检出目录按 .github/workflows/backend-regression.yml 先准备 JDK 17、Maven、Python 3.10+、Node 24、Docker 及工作流列出的镜像。在隔离工作区设置 ONVIF_EVENT_TEST_SERVER_JAR 为工作流指定且已校验的模拟器路径。Docker 构建目录仅需包含模拟器。以下命令在仓库根执行。

```sh
set -eu
python3 -B scripts/backend-regression/test_gates.py
node --test scripts/onvif-lab/plugin-menu.test.mjs
./generate-coverage-report.sh -Ponvif-lab -Donvif.ptz.simulator.jar="$ONVIF_EVENT_TEST_SERVER_JAR"
npm ci --prefix scripts/backend-regression/runner --ignore-scripts --no-audit --no-fund
out=$(mktemp -d)
mkdir "$out/runtime"
cp "$ONVIF_EVENT_TEST_SERVER_JAR" "$out/runtime/onvif-server.jar"
docker build -t "voglander-regression:$(git rev-parse HEAD)" -f scripts/backend-regression/Dockerfile "$out/runtime"
bash scripts/backend-regression/replay.sh "$out/evidence"
```

汇总核对当前 HEAD、回放提交、JAR 摘要和 Surefire XML 的模块目录。CI 以工作流的 `GOV_STARTED_NS` 为下界，缺失即停止。本地未设置该变量时，以当前 HEAD 操作日志和本次 clean verify 编译出的测试类两者较晚的修改时间为下界。缺少操作日志的干净检出可在构建前执行 `export GOV_STARTED_NS=$(python3 -c 'import time; print(time.time_ns())')`。XML 的修改时间须在下界与回放启动时刻之间，允许文件系统时间相同。可复现构建的 JAR 可能带有固定时间戳，其身份按本次构建的 SHA-256 确认。回放脚本在启动前核对候选、JAR 和完整报告，并将提交、JAR 摘要、时间边界、XML 文件信息和内容摘要的校验结果保存在只读变量中。汇总时重新读取并比对，缺件、越界或证据变化即停止。

工作流将 Maven 失败、缺失报告、路由漂移、遗漏步骤、脚本变化和清理失败视为失败。失败时先按 summary.json 中的组名查对应日志，保留原始证据后换新目录复跑。修改场景前需复核需求和预期，逐条更新受影响的契约、脚本指纹和 runner/checksums.json。升级基线时检查新增和删除的路由，不能只改计数。

## #287 定向后端验收

[原需求](https://github.com/lunasaw/voglander/issues/287) 中，本次保留 52 个状态场景和 4 个 Java 方法。GitHub 按 [287.json](../../.github/backend-tests/287.json) 检查选例和报告判定，另用一个不依赖私有输入的 JUnit 方法验证写入器拒绝缺少运行标识和覆盖旧结果。真实接口验收需私有输入，在独立环境执行。两类结果分开记录。

### 准备与执行

使用干净的候选提交，在仓库根目录执行。准备 Python 3.10+、Node 24、Docker，提前备好 `maven:3.9.11-eclipse-temurin-17`、`redis:7.2.11-alpine`、`node:24-bookworm-slim`、`python:3.12-alpine` 和 [ONVIF 脚本](runner/kits/onvif/runtime.sh)指定摘要的 ZLM 镜像。使用上文的模拟器构建回归镜像，容器用户 10001 必须能读取它。两套入口从当前提交归档，在无外网的临时容器里离线构建，使用合成账号、私有数据库和回环依赖，不连接现役服务。

- `VOG_APIFOX_CONTRACT` 指向单独保存的脱敏导出 `vog-paired-287-v4`。`VOG_APIFOX_SHA256` 使用交接时独立核定的原始字节摘要。核对项目 6629203、分支 6336767、版本与审核摘要。仅在 Apifox 维护接口样例。
- `VOG_MAVEN_REPOSITORY` 指向完整离线依赖目录，含 `io.github.lunasaw:onvif-server:0.1.2`。容器只读挂载。`VGL_RUNTIME` 指向已构建的回归镜像，`VGL_NEWMAN` 指向按 `runner/package-lock.json` 安装的 `node_modules` 目录，使用 Newman 6.2.3。
- 每次运行用新的仓库外私有目录。下例执行本次全部保留项。若仅复核部分场景，用组名或 ID 精确指定，禁止空选、重复和重叠。只选 Java 方法时用逗号分隔 `VOG_PAIRED_METHODS`，再次核验报告须沿用相同选例。

```sh
set -eu
private=$(mktemp -d)
export VGL_NODE=node:24-bookworm-slim
python3 -B scripts/backend-regression/test_apifox_alignment.py
python3 -B scripts/backend-regression/state/test_selection.py
python3 -B scripts/backend-regression/state/replay.py --out "$private/state" \
  --select core settings corrupt network gb onvif cloud map
unset VOG_PAIRED_METHODS
bash scripts/backend-regression/paired.sh "$private/java"
python3 -B scripts/backend-regression/verify_paired.py "$private/java"
```

### 场景与证据

| 组 | 场景 | Newman 请求 | 断言 | 状态检查 |
| --- | ---: | ---: | ---: | ---: |
| core | 32 | 422 | 1359 | 177 |
| settings | 5 | 73 | 249 | 23 |
| corrupt | 2 | 12 | 40 | 2 |
| network | 1 | 8 | 28 | 2 |
| gb | 3 | 59 | 169 | 5 |
| onvif | 7 | 162 | 491 | 13 |
| cloud | 1 | 24 | 67 | 4 |
| map | 1 | 5 | 15 | 1 |
| 合计 | 52 | 765 | 2418 | 227 |

[选例表](state/selection.py) 保留源步骤编号。765 次已含 9147856 的 3 个会话步骤和 9148017 的 12 个设备准备步骤，不含额外状态回读。单选 9147967 时自动补 9147966 准备底图。9147859 的拒绝请求保持匿名，独立会话只借用 9147887 的三个 GET 模板核对前后状态。9147888、9148031 和 9148101 仅执行表中指定步骤。天眼工作台和视觉任务继续暂缓。9147882、9147884、9147887、9148021、9148034 未纳入执行。v4 附加场景 9149238、9149239 的 22 步和 77 条断言在 `unselectedSupplements` 单列，不计通过。

检查 `state/summary.json` 的提交、树、构件、私有输入、选例和每组结果。每组 `newman.json` 记录原步骤引用、请求及脚本指纹、顺序、状态码和断言数，`state.json` 记录关联行摘要、隔离依赖的调用情况或回读结论。刷新后注销的验证合在同一项。缺步、错序、跳过、状态异常或清理失败均不能放行。

[ApifoxContractTest](../../voglander-web/src/test/java/io/github/lunasaw/voglander/web/api/runtime/ApifoxContractTest.java) 的静态成员类 `Business` 由 `paired.sh` 按完整类名和方法显式选中。常规 Maven 只选外层的写入器检查。私有验收使用临时 SQLite 和随机回环端口。四个方法分别检查角色生命周期与授权回读、协议验证台保存失败后保留原值、损坏的 ONVIF 配置未被静默替换、并发和未激活播放读取被拒绝。`roleLifecycle`、`failedProtocolLabSaveLeavesOriginalValue`、`damagedOnvifSettingIsNotSilentlyReplaced`、`labPlaybackRejectsConcurrentAndInactiveReaders` 依次发出 44、5、5、8 次请求。按 `java/summary.json` 核对实际选例、隔离网络、容器回收、Maven 退出码、Surefire XML 与逐方法轨迹的运行标识和摘要。只验部分方法看 `selectionPassed`，四项齐全才可认定 `passed`。

私有导出、编译后的选例、日志和原始报告均留在仓库外。保留失败证据，使用同一提交和输入在新目录复验。通过范围限于所选步骤和方法。

### 显式全量 Mock 契约验收

只有明确要求全量 Mock 时才执行。小改动继续使用 Issue 选测。使用独立的干净工作树、JDK 17、已备好的 Maven 离线仓库和 Node 依赖。设置 `VOG_APIFOX_CONTRACT` 指向同版私有脱敏 v4 文件，`NODE_PATH` 指向安装了锁定版 postman-sandbox 的 node_modules。先归档已有 Surefire 报告，然后在仓库根目录指定一个新的私有证据目录。

```sh
python3 -B scripts/backend-regression/full_mock.py "$EVIDENCE_DIR" \
    --settings "$OFFLINE_SETTINGS" --repository "$MAVEN_LOCAL_REPO"
```

入口按 [全量清单](full-mock-287.json) 显式选择进程内测试。先核对源文件与各脱敏投影的字节摘要，再离线运行并使用 `gate.py reports` 核对 SHA、当轮报告、方法、实例与跳过情况。原始 Maven 日志、输入和 XML 仅保存在各自私有目录。若输入或报告有差异，保留失败证据，不切换真实环境。

清单把当前契约和相关业务前提列在 `tests`，历史回归列在 `supplemental`。后者不能独立证明同版协议通过。不要将重复运行的投影与原脚本、异步分派和准备步骤累加成路由覆盖数。共享入口的匿名拒绝只能证明访问边界。天眼、视觉业务以及包含这两类业务的混合用例暂缓。新增方法时核实没有真实依赖，按实例数更新清单和离线检查，并记录新增来源。
