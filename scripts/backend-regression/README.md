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
