# 后端回归

## 日常 dev 选测

小 Bug 每次只跑关联测试。按[验收门控](../../docs/development/workflow.md#5-阶段五验收门控)先登记原失败、影响范围、直接依赖和选例理由。开发、独立 QA、返修、提交、PR 与合入 `dev` 保持同一业务范围。测试缺失先补用例，影响变化只补新增项。天眼工作台和视觉任务业务继续暂缓，不计通过。

`Backend regression / full` 与 `GitHub CI / build` 保留原检查名。两者在指向 `dev` 的 PR 上检出事件的完整 head SHA，按目标分支与 head 的共同祖先比较。推送至 `dev` 时前者比较事件的 before 和 after。只读取本次变更的选测清单，不解析 PR 标题、评论或命令。按路径触发的其他必需检查仍保留。

| 变更 | 检查 |
| --- | --- |
| 仅文档 | 核对差异和空白。开发和 QA 另核对说明、链接与示例。 |
| 现有项目 Skill 入口或影响分析 | 仅修改 `scope.py` 中 SKILL_DOCS 明列的四个入口及 impact.md 时，按 policy 验选测器和项目链接。可同时修改文档与已登记的检查器。新增、删除、链接替换、脚本和混合业务差异不走该分支。 |
| 选测规则或上述两份工作流 | 运行 `python3 -B scripts/backend-regression/test_scope.py -v`。混合改动另验清单。 |
| 日常 Java、Mapper 小改动 | `full` 依清单按环境合并去重，执行指定方法。`build` 复核相同选例，保留跳过测试的编译打包，不重复执行方法。 |
| 独立验收资产 | `full` 只执行指定的离线检查，`build` 仍编译打包。私有业务场景由开发与 QA 各自在隔离环境运行并单独交验。 |
| 未映射的小改动（如单个 SQL 或配置文件） | 明确失败，先补充受控选择器和关联测试，禁止用无关方法或自动全量替代。 |
| 较大代码改动、首次创建分支 | 保留原检查。较大改动携带不适用的选测清单时阻断。 |

### 随修复提交选测清单

文件位于 `.github/backend-tests/<Issue号>.json`，参见[实际清单](../../.github/backend-tests/324.json)。每次修复都要新增或更新对应清单。复用历史方法时更新本次文件范围和原因。适用范围内缺少清单、空选、漏列、错列、重复字段、路径越界或未知字段均阻断。

- `files` 为相对仓库根目录的路径数组。所有本次清单的并集必须恰好覆盖改动，删除和重命名旧路径也计入。排除选测清单、上述两份工作流、同目录的 `scope.py`、`focused.py`、`test_scope.py` 和文档。文档限根目录的 `README.md`、`AGENTS.md`、`CLAUDE.md` 及 `docs/`、`api/`、`scripts/backend-regression/` 下的 Markdown。
- `reason` 简述关联行为和选择理由。审阅时逐项核对 Issue、改动方法、关联测试、依赖条件和私有场景证据。路径检查不能判断业务断言是否充分。
- `tests` 为完整包名加 `测试类#方法名` 的非空数组，每个方法单列。只接受 `voglander-web/src/test/java/io/github/lunasaw/voglander/` 中的 `*Test`、`*Tests` 或 `*IT`。变更的测试类要有对应选择。禁止通配符、参数和命令。支持现有生产模块的 Java 源码、Repository 的 `mapper/*Mapper.xml` 及 Web Java 测试。生产源码、Mapper 和常规测试类合计至多 12 个文件、1000 行增删可使用选测，超限按原检查处理。
- 参数化或重复方法在 `counts` 对象中以完整的 `测试类#方法名` 为键，正整数预期调用次数为值。只允许引用本清单的 `tests`。普通方法默认各执行一次。例如三个方法中有一个含两个参数样本，就为该方法登记 2，每个环境必须实跑三个方法、四次用例，序号完整且不重复。
- 可选 `fixture` 为单个环境名或不重复的环境名数组，每个环境执行该清单的全部方法。`default` 使用默认测试配置。`redis` 使用隔离 Redis 7.2.11，关闭模拟，选库 15。`postgres` 使用临时 PostgreSQL 16 初建库，`postgres-regional` 另应用区域迁移。只在一次性 CI 主机使用回环端口，临时数据库凭据每次生成，仅用环境变量传递。其他依赖和数据库方言另在私有隔离环境留证。
- 验收脚本使用 `assets` 数组，每项为 `TestClass.test_method`。必须同时提交并在 `files` 中列出固定的 `scripts/backend-regression/test_issue_<Issue号>.py`。只写无需私有凭据或导出文件的关联 unittest。可登记同目录树下的 Python、Shell、JavaScript、JSON、XML、CSV 和 Java 验收文件。只有独立资产及依赖私有输入的 Web 测试辅助类和 `*IT` 可省略 `tests` 和 `fixture`。生产代码及常规测试类仍须选 JUnit 方法。离线检查不能作为业务通过证据。

在干净检出目录用 Python 3.10+ 预览提交后的选择。以下命令只核对范围，不执行测试。

```sh
python3 -B scripts/backend-regression/scope.py plan pull_request "$(git rev-parse origin/dev)" "$(git rev-parse HEAD)"
```

本地按清单在隔离环境准备依赖，再将所选方法以逗号连接传给 Maven 的 `-Dtest`，示例见[测试指南](../../docs/development/testing/README.md)。`-Dsurefire.failIfNoSpecifiedTests=false` 允许上游无测试。CI 只认本轮 Web 模块新生成的 Surefire XML，逐项核对方法集合和实跑数。Maven 失败、空选、漏跑、额外方法、错误、跳过和旧报告均阻断。GitHub 仅输出脱敏指标。独立 QA 仍需核对候选 SHA、同摘要输入、权限和状态回读。

## 完整回归

手动触发 `Backend regression` 运行原有完整流程。非日常变更如需在 PR 和合入 `dev` 时明确执行完整回归，可提交唯一一份清单，仅包含 `full`（布尔值 true）、准确的 `files` 和 `reason`。小 Bug 不使用这个入口。其他分支的 GitHub CI 沿用原专项和打包。以下命令仅适用于明确的完整回归范围。运行器不接收远程站点地址。Docker 中仅使用回环网络和临时数据，外部设备及供应商用合成依赖替代。

### 检查范围

- 根目录的 generate-coverage-report.sh 运行一次 Maven clean verify，检查 Surefire 结果和七个生产模块的 JaCoCo 行、分支统计。聚合口径沿用父 POM 的排除项。未满足外部依赖而跳过的测试单列。JaCoCo 仅测 Maven 测试 JVM，独立 JAR 场景不计入。
- runtime.json 固定主站、验证台的开关和各自路由。inventory.py 通过正式启动脚本在隔离环境比对 Spring 注册表，按方法和路径逐条核实。合计 476 条，旧套件覆盖 442 条，新增的 34 条由 RuntimeRoutesHttpTest 在随机端口实测。路由相符本身只证明入口存在。
- runner 复用原 Apifox 集合的 163 个场景，按脚本指纹和合成输入校验，另有地图 4 个、异常 2 个。replay.sh 核实共 2243 次请求和 7242 条断言，另验退出后旧令牌的拒绝结果、流式事件和数据清理。最小复现不重复计数。媒体样本由 FFmpeg testsrc2 和纯色信号生成，固定字节以复验 Range 和整段内容。
- GitHub 只上传汇总、路由状态、覆盖率文件。测试输出目录可能含运行时凭证，禁止提交或整包上传。不要指向现役站点或复用已有数据库。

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

工作流将 Maven 失败、缺失报告、路由漂移、遗漏步骤、脚本变化和清理失败视为失败。失败时先按 summary.json 中的组名查对应日志，保留原始证据后换新目录复跑。修改场景前需复核需求和预期，逐条更新受影响的契约、脚本指纹和 runner/checksums.json。升级基线时检查新增和删除的路由，不能只改计数。

## 同版 Apifox 专项验收

[需求 #287](https://github.com/lunasaw/voglander/issues/287) 使用 Voglander 项目 6629203、分支 6336767 的同一份私有脱敏导出。先在 Apifox 维护规则、请求示例和场景，再由协调人冻结 JSON 并提供 SHA-256。两端各自复制文件，禁止把导出、临时账号、原始请求、截图或报告提交到仓库。专项 Java 用例和来源核验只读取导出数据。新增的 Newman 场景按指定 ID 在脚本摘要校验后执行。所有入口固定使用隔离本机地址。

### 按步骤补验状态

当前只运行已选的非暂缓业务。天眼工作台、视觉任务及进入它们的流程保持暂缓。以下命令保留完整历史资产，未选步骤不计通过。GitHub 的 `.github/backend-tests/287.json` 只做离线选例和证据检查，真实服务验收使用独立私有副本。

`state/replay.py` 先核对冻结文件、原始分组和请求脚本指纹。用 `--select` 指定一个或多个场景 ID 或组名，禁止空选、重叠和越界。选例按原有顺序执行。9147888 只回放共享登录、刷新、注销及其检查，9148101 只操作地图配置。9148023 可单独执行，其余国标回环需要 9148017 的临时设备、目录和媒体节点。9147967 需要已保存的底图。9147859 保持匿名，用 9147856 的独立临时会话回读推流与回环配置，随后注销。依赖步骤单独计入请求数。

| 组名 | 观察边界 |
| --- | --- |
| core | 权限、配置、设备及通道、级联、代理、任务、图像、ONVIF 边界、协议验证台、共享刷新和 ZLM 替身 |
| settings、corrupt、network、map | 角色拒绝、配置文件保护、私网策略、独立路线设置 |
| gb、onvif | 独立合成回环的事件、跨节点应答、会话续约、拒绝、摄像机探测、代理与录像 |
| media、cloud | 播放控制参数和无状态签名授权拒绝 |

按上文准备候选构件、已核对的 VOG_APIFOX_CONTRACT 与 VOG_APIFOX_SHA256、VGL_NEWMAN 和本机 VGL_NODE 镜像。onvif、cloud 还使用上文的 VGL_RUNTIME。给每次运行独立的仓库外输出目录。

```sh
export VGL_JAR="$PWD/voglander-web/target/voglander.jar"
export VGL_SHA="$(shasum -a 256 "$VGL_JAR" | cut -d' ' -f1)"
python3 -B scripts/backend-regression/state/replay.py --out "$private/state" --select 9147883 9147884
```

每组的 `selection.json` 是私有导出编译结果，`newman.json` 保存逐请求实测引用、顺序和断言，`state.json` 用相同引用保存前后观察、回读或不适用理由。写入比对实际主键、父级关联和请求字段。拒绝逐笔比较关联行及配置文件摘要。外部命令仅证明受理、审计、合成回环或替身调用。未提供凭据的幂等退出没有目标会话，签名票据不落表，分别核对原响应和拒绝无票据。服务、数据库和依赖均在临时 Docker 隔离环境，`clean` 标记清理完成。检查 `summary.json` 的提交、输入、构件、选例、结果及各报告摘要。缺步、乱序、跳过、断言或状态错误均不能通过。不把选中项汇总为历史完整回归结论。

### 定向 Java 验收

在干净候选工作树根目录准备 Python 3.10+、Node 24 并设置三个环境变量。VOG_APIFOX_CONTRACT 指向本端独立副本，VOG_APIFOX_SHA256 取自交接时另行核定的摘要，VOG_MAVEN_REPOSITORY 指向备齐测试依赖及工作流指定 ONVIF 模拟器的本地离线仓库。预先准备 maven:3.9.11-eclipse-temurin-17 镜像。输出路径须位于仓库外且尚未创建。

```sh
private=$(mktemp -d)
VOG_PAIRED_METHODS=anonymousRoleWriteDenied,memberRoleWriteDenied bash scripts/backend-regression/paired.sh "$private/paired"
```

运行器从当前 Git 提交归档，创建无外网、无宿主端口、依赖缓存只读的临时容器。候选 ApplicationWeb 使用随机回环端口和专用临时 SQLite。临时库核实路径后才写入合成账号、角色、菜单和设备。合成视觉工作进程、SIP、媒体、Redis 由本轮隔离替身提供。天眼使用内置行政区和合成任务，按测试步骤调用原定时清理方法。固定回环端口仅在容器内使用。用例名采用 IT 后缀，避免默认 Maven 测试在缺少私有导出时误跑。

- ApifoxBusinessIT 验收登录与会话失效、角色授权及拒绝后回读、设置读写故障、国标验证台命令与播放、天眼任务和证据。匿名和普通成员分别测试，拒绝后核对详情、列表及实际授权行。
- ApifoxVisionIT 验收条件启用的合成视觉接口。任务创建、幂等和停止调用真实服务。停止后调度器未运行，约定状态为 CANCELLING。分页、批次和预览使用从本版契约预置的合成历史，仅证明读取链路。媒体检查内容类型和完整字节。
- ApifoxPluginIT 独立开启三个插件开关，保留应用完整启动结果。ApifoxPluginComponentsIT 单独启动内嵌 Tomcat 和 Spring MVC，使用合成身份、站点授权、已发布插件投影和录像提供者，验收控制器和服务。插件任务列表拒绝独立比较控制器异常与经原全局异常处理器转换后的 HTTP 响应，与合成视觉任务拒绝分开记录。组件结果不能补齐候选启动失败造成的 HTTP 缺口。
- ContractRequests 将实际方法、路径、查询、身份模式、请求体、幂等键及事件游标与 requestCases 对应。动态任务 ID、事件、票据和游标由前一步实测结果绑定。接口响应定义、Mock、规则键及请求示例 ID 必须相互对应。角色与会话等专项也直接核验绑定规则。时间过滤以新库种子为依据，平移整个 15 分钟窗口，逐次记录偏移和时长。未过滤的角色页完整回读预置两行，另核对合成行与过滤页一致，按 #297 核对实际 total 与合成结果数。该结果只证明合成行投影和预置行稳定。

VOG_PAIRED_METHODS 必填，仅接受 verify_paired.py 的 ACTIVE_METHODS 中以逗号分隔的方法。上列暂缓用例保留源码。读取 paired/summary.json 中的 selection 和 selectionPassed 核对指定方法。passed 保留给完整历史清单。另查测试结论、按层核验数、缺失的请求示例及需要完整应用补验的请求。traces 按测试方法保存脱敏证据，xml 和 maven.log 仅限私有排错。出现断言失败、启动错误、缺失证据或仅有组件结果时，运行器返回非零。保留原目录，使用相同提交和原摘要向新目录重放。不得用组件成功覆盖完整应用失败，不得通过放宽断言或替换样例消除差异。

### 定向 Newman 回放

先按「本地复验」完成候选构建和 Newman 6.2.3 安装。VGL_NEWMAN 应指向实际 node_modules 目录，默认使用仓库下的 scripts/backend-regression/runner/node_modules。候选 JAR 固定为本工作树的 voglander-web/target/voglander.jar。运行器使用本机已有的 maven:3.9.11-eclipse-temurin-17、redis:7.2.11-alpine 和 docker.m.daocloud.io/library/node:24-bookworm-slim 镜像，可通过 VGL_NODE 指定已准备好的等价 Node 24 镜像。不会拉取镜像。原 replay.sh 同样接受 VGL_NODE，先查本机完整镜像 ID，再用于临时启动脚本，无须添加或更改全局镜像标签。

```sh
export VGL_NEWMAN="$PWD/scripts/backend-regression/runner/node_modules"
VOG_PAIRED_SCENARIOS=9148643 bash scripts/backend-regression/paired-newman/run.sh "$private/three"
```

VOG_PAIRED_SCENARIOS 必填。可选 9148642 角色的 30 步、118 条断言，或 9148643 认证的 15 步、52 条断言。用逗号分隔可选择两组。9148644 暂缓。先校验完整原件、三组摘要及原 60 步、228 条断言，再过滤执行。临时数据库只预置合成禁用账号和两个菜单。three/inputs 记录提交、构件、导出摘要。three/report.json 逐条比较 expectedRef 与 observedRef，分别核对顺序、实跑请求和断言数。缺失、重复、乱序、跳过和失败均返回非零。three/clean 标记清理完成。

在仓库根目录执行以下小范围检查。第一条只使用执行元数据，第二条读取当前私有导出校验实际步骤编号、编译指纹和历史场景的观察格式，两条均不启动业务服务。

```sh
node --test scripts/backend-regression/paired-newman/order.test.cjs
python3 -B scripts/backend-regression/test_apifox_alignment.py
```

### 历史完整回放的来源核对（暂缓期间不执行）

上面的 paired/inputs.json 只证明导出与审核过的场景集合一致。在同一提交完成前文构建，保留候选 JAR 和两个契约环境变量。将前文 replay.sh 的调用替换为下面带采集选项的命令，仅执行一次，使用新的输出目录。

```sh
VOG_APIFOX_CAPTURE_SHAPES=1 bash scripts/backend-regression/replay.sh "$out/evidence"
python3 -B scripts/backend-regression/verify_apifox.py \
  --replay "$out/evidence" --output "$private/replay-index.json"
python3 -B scripts/backend-regression/verify_sources.py \
  --scenarios "$private/replay-index.json" --paired "$private/paired/summary.json" \
  --traces "$private/paired/traces" --output "$private/basis.json"
```

verify_apifox.py 逐步核对请求和断言脚本指纹、场景与步骤引用、执行顺序、HTTP 状态和实际断言数。只允许在隔离来源完全相同的情况下归一化八条地图引用脚本和一条快照 URL 断言。输出会注明未关联端点的历史步骤，它们只可作为原场景请求证据。验收回执同时记录候选完整 SHA、导出摘要、回放构件摘要、失败与未测项。

VOG_APIFOX_CAPTURE_SHAPES=1 只在临时汇总脚本中增加字段类型和实际执行顺序采集，隐藏动态键，保留原 15 份场景和集合的摘要校验。每条 observedExecution 来自 Newman 实际游标、请求方法和请求项名称的 SHA-256。名称允许重复，因此每份集合从位置 0 开始，跨文件夹连续递增且迭代号须为 0。verify_apifox.py 逐项比对编译集合的方法、名称摘要和当前位置，拒绝跳过、缺项及错序。完整回放应有 orderedExecutions 和 shapes 各 2243 条。未启用采集时可以执行基础回归，但不会生成顺序证明或字段对照结果。

verify_sources.py 校验提交、契约、变量来源和端点，逐项记录响应状态、业务码、字段缺失、新增和类型差异。历史场景可作为同端点响应对照，只有实际参数核验过的请求才标明请求示例 ID。等待采样的中间步骤、组件结果、仅能关联的规则和申请授权失败均保留各自标记。basis.json 不代表前端交互验收通过。
