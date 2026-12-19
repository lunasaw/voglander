# 异机运行指南

日常按[接口契约测试](../../../../docs/development/workflow.md#后端独立验收)在进程内使用 Mock 数据，不启动下列环境。仅用户明确要求真实验收时才取指定步骤，全量另需明确要求。涉及设备或媒体实测时可复用[公共环境](e2e.md#公共环境)。先核对运行版本和 JAR 摘要，按[场景](e2e.md#按场景选用)区分公共模拟器与仓库默认构建版本。公共后端的[快速重开自检](e2e.md#国标停流和快速重开)只覆盖其实际运行版本。验收不授权切换或恢复公共服务。

在其他机器验收国标设备，或候选需要独占 SIP 上级、Hook 或写入状态时，按[外置模拟器说明](../../../../deploy/single-site/README.md#外置-gb28181-模拟设备单台隔离联调)准备独立 Compose 项目、凭据和同版镜像。只启动 `external-simulator` 及其依赖。单节点时在测试覆盖文件中把 `media.environment.VOG_ZLM_STOCK_KEEPALIVE` 设为 `"false"`，核对后端单节点回调和心跳。在共享网络命名空间内调用候选 API，或用本轮专属回环入口访问。

下文包含完整产品页面的复跑流程。只有明确要求前端或联调时才准备前端仓库、浏览器和截图。后端独立验收只取所需后端步骤。

## 准备

按用户指定的真实验收范围准备依赖。签出 Voglander 并记录 `git rev-parse HEAD`。页面验收另签出匹配的 voglander-vben-frontend 并记录 SHA。不要依赖旧的 PR 分支名、开发机已有数据库、共享 Maven 本地构建或 Cloud 专属路径。按范围核对关联接口测试，CI 和本地要用相同 SHA。页面出画验收使用支持 H.264 的浏览器。

- 推荐 Linux + Docker Engine/Compose v2；macOS 用 Docker Desktop 并从宿主机确认 ICE/回环可达。Windows 用 WSL2 或 Linux VM，浏览器和实验栈尽量在同一网络命名空间，不能把 WSL 与 Windows/物理网络 NAT 当成已验证。
- 前端依赖由仓库的 Node engine、`packageManager` 和锁文件决定；按 `pnpm install --frozen-lockfile` 安装，`pnpm exec playwright install chromium` 准备浏览器（Linux 缺系统依赖时安装对应依赖）。使用系统 Chrome 时传 `CHROMIUM_EXECUTABLE`，不要为日常环境关闭浏览器沙箱。
- 原生已验操作脚本需要 Python 3.10+、`playwright`、FFmpeg（libx264/drawtext）、Redis、Java 17、与本机 OS/架构匹配的 ZLM。用 Python venv；通过 `python -m pip install playwright` 安装。Linux 制品不在 macOS/Windows 本机执行，请改用 Linux。
- 指定 Actions 构建时，记录 run/制品标识、归档摘要、checkout SHA、二进制 `version` 和 `getApiList`。PR head 与 merge checkout 可不同；选配未编译不等于 Starter 缺功能。合法下载需用户已有权限；制品过期或超限就标阻塞，不能用近似镜像冒充。

## Docker：独立单站点真流

此脚本会运行多组页面测试。仅在用户明确要求真实联调且覆盖脚本全部场景时，在后端仓库根目录执行。使用独立端口。

```bash
export VOG_FRONTEND_DIR="/absolute/path/to/voglander-vben-frontend"
(cd "$VOG_FRONTEND_DIR" && pnpm install --frozen-lockfile && pnpm exec playwright install chromium)
bash .agents/skills/voglander-development/scripts/product-smoke.sh
```

脚本从当前 checkout 构建，在新的 Compose 项目和一次性卷运行，随机端口只用于 HTTP；现有 Compose 的 SIP/ICE/RTP 固定端口绑定到回环，如冲突改用独立端口或换机器。退出只清理本次 Compose 项目的容器/卷。测试使用产品管理页/正式接口，检验国标通道设备录像、媒体管理 FLV/WebRTC、平台云录像。证据输出到脚本打印的目录。若仅有后端 checkout，用 `scripts/lab-e2e/README.md` 的实验台验证 `FIRST_FRAME` 与独立重启后的 `NO_RTP`；这不能替代正式产品页面。

独立双 JVM 信令参阅 `deploy/single-site/tests/SIGNALING-INDEPENDENT.md`；其预置位/布撤防可用现有 `run-preset-guard-independent.sh`，其固定回环端口须空闲。全指令矩阵用 `signaling-acceptance.py`，见同目录 `SIGNALING.md`。不要把回放 INFO 或 BYE 只以 HTTP 回执算通过。压测使用内部 Lab 与有明确版本的外部模拟器分开跑，按计划采样注册、首帧、连续播放、片段完整性、错误率和回收，再比较，不用单次烟测估算容量。

## 原生：真实拉流代理页面和帧级控制

仅在用户明确要求真实页面联调时构建本轮后端和前端。后端使用 Maven reactor 打包并记录 fat jar 摘要，前端用 `pnpm --filter @vben/web-antd build`；已有物料也可传绝对路径。用选定上游制品的 ini 作为输入，脚本会重写媒体管理地址、凭证、监听端口和 Hook；不要传生产 ini。
```bash
export VOG_JAR_PATH="$PWD/voglander-web/target/voglander.jar"
export VOG_DIST="$VOG_FRONTEND_DIR/apps/web-antd/dist"
export ZLM_BIN="/path/to/MediaServer" ZLM_CONFIG="/path/to/config.ini"
# JAVA_BIN、REDIS_BIN、CHROMIUM_EXECUTABLE 可选；PATH 里的 ffmpeg 必须可运行。
python3 .agents/skills/voglander-development/scripts/proxy-playback.py
```
成功报告、截图路径会输出；非零代表没有通过。原生脚本默认用本机随机回环端口、独立 Java/Redis/ZLM 子进程、临时数据库；媒体用 FFmpeg 合成时间标记，不含人脸或来源不明的素材。验收跨文件/跨午夜时参阅前端仓库 `docs/acceptance/47098910413/` 的专门用例；不可用代理测试替代云录制。

## 常见异机问题

- 客户端连错实例时首先检查进程、两边的 SHA、版本、请求到达地址与实际打包依赖。设置回环地址绕开系统代理；只对需要的回环域名配置 NO_PROXY。
- WebRTC 有 SDP 没画面：查 H.264 编解码协商、ICE 候选/连通性、RTP 包与 `getStats`；最终用 `requestVideoFrameCallback` 或可验证的解码计数证明画面。
- HTTP-FLV 经反代不出画：代理要流式透传，不能把无限响应先读完才转发。跳转返回成功但显示旧画面，验证缓存/播放器刷新，再用画面内容确认真正跳转。
- 先确认端口、流、SQLite 和缓存数据的归属，避免把上轮的结果计入本轮。隔离候选使用独立端口、库卷和缓存，使用公共国标通道前检查空闲状态。

## 测试 skill 自身

`bash .agents/skills/voglander-development/scripts/test-product-runner.sh` 会在不同工作目录、带空格的前端路径下，验证这里的启动参数、退出码传播与清理。它使用命令桩，不启动真实 Docker，不是产品验收。仅在用户明确指定的真实验收中使用上面的产品运行命令。
