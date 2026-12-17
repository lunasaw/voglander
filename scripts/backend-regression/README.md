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
