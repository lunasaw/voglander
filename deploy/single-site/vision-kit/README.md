# Voglander P0 离线演示

适用于 **Apple 芯片 Mac、macOS 26 或更新版本、可用的 MPS**。本轮使用 macOS 26.1。预留 4 GB 磁盘空间。整包解压后即可在本机使用，不依赖 Docker、Homebrew、开发仓库、外部摄像头或网络下载。仅供单机隔离演示，勿暴露到局域网或生产环境。

## 第一次运行

1. 收到 `Voglander-P0-macOS-arm64.tar.gz` 和同名的 `.sha256` 文件后，在文件所在目录核对摘要并解压。

   ```bash
   shasum -a 256 -c Voglander-P0-macOS-arm64.tar.gz.sha256
   tar -xzf Voglander-P0-macOS-arm64.tar.gz
   cd Voglander-P0-macOS-arm64
   ./Check.command
   ./Start.command
   ```

2. 也可以在访达中先打开 `Check.command`，通过后双击 `Start.command`。检查只验证文件、Java 类、模拟器编译、编码器、视频解码和 MPS 能力，不启动站点。请从可信渠道接收完整包，遵循本机对于未公证程序的安全策略。
3. 等终端打印本轮随机密码，再打开 [人员检测](http://127.0.0.1:19666/vision/pipeline)。登录 `mps-observer`，选择「新建检测任务 → MPS Camera → 预览画面 → 启动检测」。同一轮四个账号共用该演示密码，重开会更换。终端请保持开启。
4. 看到第一次有效分析为「有人」后，在启动窗口输入 `a` 并回车。等页面刷新到「无人」，再输入 `p` 并回车。每 5 秒采样一次，首次加载模型可能较慢。首帧没有变化事件，后两次切换依次产生「离开」「出现」。
5. 用另一个浏览器会话登录 `mps-reviewer`，打开任务的事件记录，查看两条记录和原图。操作员停止任务后，复核员仍可在本轮复核。终端输入 `q` 并回车停止这一轮服务。

## 端口与初始数据

| 项目 | 默认值 |
| --- | --- |
| 页面 | `127.0.0.1:19666`，`/api` 只去一层前缀 |
| 后端 | `127.0.0.1:19818`，临时 SQLite 和独立图片目录 |
| Redis、模拟器控制、ZLM HTTP / RTSP | 独立回环动态端口，SIP 禁用，推理使用本轮私有 Unix socket |
| 管理员 `admin` | 已发布「人员出现检测」，可管理授权 |
| 操作员 `mps-observer` | 仅获该通道的使用权，可预览和管理任务 |
| 复核员 `mps-reviewer` | 仅获该通道的复核权 |
| 普通用户 `mps-outside` | 无模板授权 |
| 设备 | 1 路在线 `MPS Camera / MPS stream`，模拟场景 `S1`、通道 `C1` 主流，默认有人 |
| 业务结果 | 初始无任务、事件或证据，操作后实时产生 |

端口冲突时不会停止已有进程。可执行 `./Start.command ui --web 29666 --api 29818`，用终端打印的新地址登录。前端和后端都只监听回环地址。不要把整个解压目录通过 HTTP 共享。

每次启动都在终端显示的 `/tmp/v0ui-…` 私有目录中新建数据。退出后保留本轮库、日志和证据供本地核对，临时目录可能被系统清理。启动失败先看 `services.log` 和 `backend.log`。请勿转交已运行的数据目录。现有站点的 `app.db`、用户、JWT 和媒体密钥不会打入交付包。

## 素材与其他验收入口

打开包内 `Materials.html` 可离线按机位预览。模拟器 JAR 与 `device/materials/` 含同一份 27 张 JPEG 和 23 段 MP4，索引为 `index.tsv`。公交站和咖啡图沿用原验收摘要。机器人三机位、橙衣和蓝衣各五机位、两组几何素材以及天眼固定样例随包提供。D 和 C50 只有原有静帧。P0 仅接入上述一条人员检测流，不运行旧的合成检索容器。更多素材说明见包内 `device/person-assets.md`。

以下入口沿用验收运行器和独立数据库，按需单独执行。

| 命令 | 用途 |
| --- | --- |
| `./Start.command manual` | 从未发布的模板开始，管理员手工给操作员和复核员授权 |
| `./Start.command product` | 自动验证 HTTP 发布、授权、预览、持续检测、证据访问 |
| `./Start.command controlled` | 受控调度与状态变化 |
| `./Start.command scheduled` | 自动调度、投递与撤权 |
| `./Start.command restart` | 同一轮内两次启动后端，复核同一任务和原图 |

自动入口不提供常驻网页。成功时终端输出 `PASS`，细节在本轮 `scenario-*.log`。此包复用 Spring 测试配置、模拟通道登记和原业务服务，面向验收复现。正式站点请使用单节点部署指南。

## 版本和来源

`versions.json` 记录构建提交、模型和 worker 摘要，`SHA256SUMS` 用于检查包内文件。包含 Java 17、Python 3.11.16 及 `requirements.txt` 所列依赖、Ultralytics YOLO26n-pose、FFmpeg、Redis、内置 ZLMediaKit 和管理端静态文件。前端采用 P0 验收构建 `4b7164c2`，合入 `a7efca50` 时仅变更回放测试。后端采用 `747e97a0`。

bus.jpg 来自 Ultralytics 示例，coffee 来自 scikit-image（Rachel Michetti，CC0）。其他演练素材来自 Voglander 内置生成器和天眼样例。第三方组件各自的许可随 `notices/`、JDK 的 `legal/`、Python 的包元数据和 JAR 一起保留。交付包供本地验收，外部分发前请核对组件、示例图和模型的使用条款。
