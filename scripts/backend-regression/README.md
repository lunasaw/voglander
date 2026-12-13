# 后端回归

PR 指向 dev、推送到 dev 以及手动触发工作流时，GitHub Actions 从同一提交构建测试和应用。运行器不接收远程站点地址。Docker 中仅使用回环网络和临时数据，外部设备及供应商用合成依赖替代。

## 检查范围

- 根目录的 generate-coverage-report.sh 运行一次 Maven clean verify，检查 Surefire 结果和七个生产模块的 JaCoCo 行、分支统计。聚合口径沿用父 POM 的排除项。未满足外部依赖而跳过的测试单列。JaCoCo 仅测 Maven 测试 JVM，独立 JAR 场景不计入。
- runtime.json 固定主站、验证台的开关和各自路由。inventory.py 通过正式启动脚本在隔离环境比对 Spring 注册表，按方法和路径逐条核实。合计 476 条，旧套件覆盖 442 条，新增的 34 条由 RuntimeRoutesHttpTest 在随机端口实测。路由相符本身只证明入口存在。
- runner 复用原 Apifox 集合的 163 个场景，按脚本指纹和合成输入校验，另有地图 4 个、异常 2 个。replay.sh 核实共 2243 次请求和 7242 条断言，另验退出后旧令牌的拒绝结果、流式事件和数据清理。最小复现不重复计数。媒体样本由 FFmpeg testsrc2 和纯色信号生成，固定字节以复验 Range 和整段内容。
- GitHub 只上传汇总、路由状态、覆盖率文件。测试输出目录可能含运行时凭证，禁止提交或整包上传。不要指向现役站点或复用已有数据库。

## 本地复验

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

[需求 #287](https://github.com/lunasaw/voglander/issues/287) 使用 Voglander 项目 6629203、分支 6336767 的同一份私有脱敏导出。先在 Apifox 维护规则、请求示例和场景，再由协调人冻结 JSON 并提供 SHA-256。两端各自复制文件，禁止把导出、临时账号、原始请求、截图或报告提交到仓库。专项 Java 用例和来源核验只读取导出数据。三个新增 Newman 场景在脚本摘要校验后执行。所有入口固定使用隔离本机地址。

在干净候选工作树根目录准备 Python 3.10+、Node 24 并设置三个环境变量。VOG_APIFOX_CONTRACT 指向本端独立副本，VOG_APIFOX_SHA256 取自交接时另行核定的摘要，VOG_MAVEN_REPOSITORY 指向备齐测试依赖及工作流指定 ONVIF 模拟器的本地离线仓库。预先准备 maven:3.9.11-eclipse-temurin-17 镜像。输出路径须位于仓库外且尚未创建。

```sh
private=$(mktemp -d)
bash scripts/backend-regression/paired.sh "$private/paired"
```

运行器从当前 Git 提交归档，创建无外网、无宿主端口、依赖缓存只读的临时容器。候选 ApplicationWeb 使用随机回环端口和专用临时 SQLite。临时库核实路径后才写入合成账号、角色、菜单和设备。合成视觉工作进程、SIP、媒体、Redis 由本轮隔离替身提供。天眼使用内置行政区和合成任务，按测试步骤调用原定时清理方法。固定回环端口仅在容器内使用。用例名采用 IT 后缀，避免默认 Maven 测试在缺少私有导出时误跑。

- ApifoxBusinessIT 验收登录与会话失效、角色授权及拒绝后回读、设置读写故障、国标验证台命令与播放、天眼任务和证据。匿名和普通成员分别测试，拒绝后核对详情、列表及实际授权行。
- ApifoxVisionIT 验收条件启用的合成视觉接口。任务创建、幂等和停止调用真实服务。停止后调度器未运行，约定状态为 CANCELLING。分页、批次和预览使用从本版契约预置的合成历史，仅证明读取链路。媒体检查内容类型和完整字节。
- ApifoxPluginIT 独立开启三个插件开关，保留应用完整启动结果。ApifoxPluginComponentsIT 单独启动内嵌 Tomcat 和 Spring MVC，使用合成身份、站点授权、已发布插件投影和录像提供者，验收控制器和服务。插件任务列表拒绝独立比较控制器异常与经原全局异常处理器转换后的 HTTP 响应，与合成视觉任务拒绝分开记录。组件结果不能补齐候选启动失败造成的 HTTP 缺口。
- ContractRequests 将实际方法、路径、查询、身份模式、请求体、幂等键及事件游标与 requestCases 对应。动态任务 ID、事件、票据和游标由前一步实测结果绑定。接口响应定义、Mock、规则键及请求示例 ID 必须相互对应。角色与会话等专项也直接核验绑定规则。时间过滤以新库种子为依据，平移整个 15 分钟窗口，逐次记录偏移和时长。未过滤的角色页完整回读预置两行，另核对合成行与过滤页一致，记录 total 是否存在。该结果只证明合成行投影和预置行稳定。

读取 paired/summary.json 中的测试结论、按层核验数、缺失的请求示例及需要完整应用补验的请求。traces 按测试方法保存脱敏证据，xml 和 maven.log 仅限私有排错。出现断言失败、启动错误、缺失证据或仅有组件结果时，运行器返回非零。保留原目录，使用相同提交和原摘要向新目录重放。不得用组件成功覆盖完整应用失败，不得通过放宽断言或替换样例消除差异。

### 三个新增 Newman 场景

先按「本地复验」完成候选构建和 Newman 6.2.3 安装。VGL_NEWMAN 应指向实际 node_modules 目录，默认使用仓库下的 scripts/backend-regression/runner/node_modules。候选 JAR 固定为本工作树的 voglander-web/target/voglander.jar。运行器使用本机已有的 maven:3.9.11-eclipse-temurin-17、redis:7.2.11-alpine 和 docker.m.daocloud.io/library/node:24-bookworm-slim 镜像，可通过 VGL_NODE 指定已准备好的等价 Node 24 镜像。不会拉取镜像。原 replay.sh 同样接受 VGL_NODE，先查本机完整镜像 ID，再用于临时启动脚本，无须添加或更改全局镜像标签。

```sh
export VGL_NEWMAN="$PWD/scripts/backend-regression/runner/node_modules"
bash scripts/backend-regression/paired-newman/run.sh "$private/three"
```

该入口独立执行 pairedScenarios 中的 9148642、9148643、9148644 共 60 步、228 条断言。校验完整文件摘要及已审核场景组摘要，再启动无外网的临时 Redis、候选服务和 Newman。临时数据库只预置禁用账号和两个菜单。three/inputs 记录提交、构件、导出摘要，three/report.json 逐步记录来源、HTTP 与业务码、断言数、顺序及失败位置，three/clean 标记本次容器已清理。任一断言失败会保留原失败状态，另两个运行器仍须独立完成。

每个 Newman 请求项以“场景 ID/步骤 ID”命名。three/report.json 同时保留 expectedRef 和实际观测的 observedRef，缺失或未识别的名称记为 null 并判失败。核对时 expected、actual、requestCount 都应为 60，且每个实测引用都应唯一并与预期位置一致。orderVerified 检查请求是否逐一执行，assertionsVerified 另核对逐步断言、228 条总数与跳过状态。请求缺失、重复、错序、跳过，或断言缺失、跳过、失败时，passed 均为 false。请求顺序正确时仍可出现业务断言失败。

在仓库根目录执行以下小范围检查。第一条只使用执行元数据，第二条读取当前私有导出校验实际步骤编号、编译指纹和历史场景的观察格式，两条均不启动业务服务。

```sh
node --test scripts/backend-regression/paired-newman/order.test.cjs
python3 -B scripts/backend-regression/test_apifox_alignment.py
```

### 既有场景与本次提交绑定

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
