# Voglander 后端独立启动

## Apple 芯片 Mac 互动演示

要在新机器上像验收时一样登录、预览、启动检测和复核原图，使用下面三条命令。**三个终端按表格顺序启动。** 开发版三个仓库都用 `dev`。使用主干版本时，模拟器和后端用 `master`，管理端用 `main`。每行命令都在对应仓库根目录执行。完成演示到此为止，跳过本页普通站点的建库、注册和授权。

**新 Mac 首次准备**

- 使用 Apple 芯片、原生 arm64 终端和可用的 PyTorch MPS。随模拟器提供的 MediaServer 将 macOS 26.0 设为最低部署版本。请使用 macOS 26 或更新版本，旧系统未验证。
- 安装 Git、JDK 17、Maven 3.9+、Node.js 22.22 或 24.16（含 npm 和 npx）、Corepack、uv、Redis 和带 libx264 的 FFmpeg。用 `/usr/libexec/java_home -v 17` 确认系统能找到 JDK 17，确保 `redis-server`、`ffmpeg` 等命令在终端可用。Redis 只需安装，无需启动或停止已有服务。
- 首次安装需能访问 GitHub 及其发布附件、Maven Central、PyPI、npm 和 `registry.npmmirror.com`。脚本会准备指定版本的 pnpm、Python、模型及 SIP 依赖。无需复制旧机的 Maven 设置、缓存、数据库、账号、密钥或媒体目录，也无需安装 Docker 或独立 ZLM。
- 三仓使用同一台 Mac 的同一普通用户。保持 `19090`、`19818`、`19666` 空闲，确保主目录、仓库及后端的上一级目录可写。三仓互动演示通过 `~/.voglander/vision-mac/` 交换本轮状态，仓库不必并排放置。

**模型自动准备**　后端启动时先检查 `../yolo/yolo26n-pose.pt`，再检查 `~/.voglander/vision-p0/artifacts/yolo26n-pose.pt`。Git worktree 还会检查主仓库旁的 `yolo/`。命中后校验并原地复用。都没有时，脚本从 [Ultralytics v8.4.0](https://github.com/ultralytics/assets/releases/tag/v8.4.0) 下载到后端仓库同级的 `yolo/`，无需手动拷贝或配置路径。

本地和下载的文件都先校验 SHA-256 `eb3bb8268828aeaf515cec23a4bfafd793944a86fe9af94ba7823609c14522a9`，再检查权重内部版本 `8.3.222`。运行时 Python 包单独固定为 `ultralytics==8.4.265`。只有通过两项校验的下载才会保存为正式文件。重启或清理临时演示库后仍可复用。

| 顺序 | 仓库 | 一条命令 | 等到什么再继续 |
| --- | --- | --- | --- |
| 1 | [device-simulator](https://github.com/lunasaw/device-simulator/blob/dev/STARTUP.md) | `./scripts/vision-mac.sh` | `模拟器已就绪`，打开 [19090 控制台](http://127.0.0.1:19090/) 可见 21 台演示机，P0 初始有人 |
| 2 | [voglander](scripts/backend-regression/vision_mac.py) | `uv run --python 3.11.16 scripts/backend-regression/vision_mac.py` | `后端已就绪`，监听 `127.0.0.1:19818`，本终端显示本轮随机密码 |
| 3 | [voglander-vben-frontend](https://github.com/lunasaw/voglander-vben-frontend/blob/dev/STARTUP.md) | `./scripts/vision-mac.sh` | Vite 就绪后打开 [人员检测](http://127.0.0.1:19666/vision/pipeline)，请求经 `/api` 代理到 `19818` |

**自动完成**　模拟器编译自己的控制台、加载 Git 中的 27 张 JPEG 与 23 段 MP4，启动内置 ZLM 和单路 RTSP。后端按[根 POM](pom.xml)直接从 Maven Central 获取正式 SIP SDK，使用演示专用 Maven 缓存，通过 uv 安装 Python 依赖并检查 MPS。它用临时 Redis、SQLite 和文件目录启动 [P0 演示](voglander-web/src/test/java/io/github/lunasaw/voglander/service/task/VisionMacDemoTest.java)，登记 `S1/D1/C1` 对应的 `MPS Camera / MPS stream`，发布「人员出现检测」并授权。无需改 `.env`、YAML、SIP、Redis、媒体节点、素材路径或设备国标编码。

**模板试运行**　管理员校验草稿后，可直接按“无人 → 有人 → 无人”试运行，无需切换模拟器画面。后端启动时只从本轮模拟器私有目录读取 `person-absent.jpg` 和 `person-present.jpg`，校验文件类型、大小与固定 SHA-256 后，将只读副本保存在本轮后端临时目录。互动演示忽略外部 `PERSON_JPEG` 和 `ABSENT_JPEG`。旧版模拟器缺少原图、校验或复制失败时，终端会提示“本次不提供模板试运行”，P0 预览、检测和复核仍可使用。

**两套内置 ZLM 自动启动**　后端每次生成演示密钥并检查 HTTP `28082`、RTSP `28554`、RTMP `21935`（TCP），以及 RTP `21000`、RTC `28000`（均使用 TCP 和 UDP）。媒体端口范围为 `32000–32063`。模拟器在回环地址为 HTTP、RTSP、RTP 各选一个大于 `46063` 的空闲端口，媒体范围为 `33000–33063`。脚本自动交换实际地址，P0 继续使用模拟器发布的流。后端等到 `zlm-embedded` 进入 `RUNNING` 才提示就绪。端口占用时按终端提示释放对应端口，再重启后端。

**登录体验**　四个账号使用本轮同一个临时密码。需要同时登录时用不同浏览器配置文件。

| 账号 | 操作与预期 |
| --- | --- |
| `mps-observer` | 选择人员检测模板和唯一通道，先预览，再启动持续检测。等到首帧显示有人，基线不会产生事件 |
| `mps-reviewer` | 在模拟器终端输入 `0` 回车，等页面显示无人后再输入 `1` 回车。等待下一次采样后，在「变化事件 → 查看原图」复核离开与出现两条记录 |
| `admin` | 无需自授权。可发布和使用模板、管理授权、查看所有通道和任务、预览并启动检测、暂停或恢复及停止任意用户的任务、复核变化事件和原图 |
| `mps-outside` | 未授权对照账号，不应看到人员检测入口 |

只用 `admin` 也能完成上表操作员和复核员的全部步骤。同一通道已有活动任务时，管理员再次启动会返回已有任务，任务归属不变。演示不会自动创建任务或伪造历史事件。采样间隔默认 5 秒，两次切换之间须等到**检测页面**显示新状态。管理端仅有一条检测通道，其余素材用于模拟器本地预览。模拟器的实时推流从已绑定的快照编码，平台复用这一路已发布的流，演示不经过国标注册。要自动跑完就退出，另见[单路自动验收](docs/acceptance/vision/macos-mps-yolo.md#新-mac-复现单路人员检测)。

**停止与重启**　按管理端、后端、模拟器的顺序分别 Ctrl+C。下次按上表重启，生成新的账号密码、空任务列表和浏览器偏好空间。演示不读写普通站点库。`~/.voglander/vision-mac/` 下是演示 Maven 缓存和模拟器实例，后端日志、临时库和证据图片位于终端显示的 `/tmp/vision-mac-…`。目录含私有数据，不共享、不提交。

| 现象 | 处理 |
| --- | --- |
| 端口已占用 | 先确认 `19090`、`19818` 和 `19666` 原有进程。演示不会自动关闭原服务或换端口 |
| 提示模拟器未就绪 | 等第一个终端确认抓拍成功。单独重启后端前，先把模拟器切回有人。重启模拟器后须重新启动后端和管理端 |
| 首次安装依赖失败 | 按失败的下载地址检查网络或代理，再重跑对应终端的命令。Maven 若缓存了下载失败，先用 `MAVEN_ARGS=-U` 作为本次命令的前缀。无需复制他人的 `settings.xml` 或凭据 |
| 模型下载失败 | 确认能访问 GitHub Releases，且仓库上一级允许创建 `yolo/`。修复后重跑后端命令。也可单独执行 `uv run --no-project --python 3.11.16 python -B scripts/backend-regression/vision_mac.py --prepare-model`，只准备模型并输出路径 |
| 模型版本、SHA-256 或文件类型不符 | 脚本停止并保留原文件，不跟随模型软链接。核对提示路径，将异常文件移到备份位置后重启后端 |
| 后端启动失败 | 先看终端提示，再查本轮 `backend.log`、`redis.log`。确认 JDK 17、模型摘要和 MPS 可用，首次编译完成前不要启动管理端 |
| 打开页面没有演示账号或机位 | 确认三个终端都用上表命令、相同系统用户和本轮口令。普通 `web.Main --v2` 空目录只有默认场景，普通站点不会创建上述四个演示账号 |

## 机位与素材如何对应

模拟器的 [vision 目录](https://github.com/lunasaw/device-simulator/tree/dev/src/main/resources/media/vision)收录了相同场景的示例文件。互动演示在模拟器中绑定素材。旧版[合成检索插件](plugins/synthetic-vision/README.md)仍由自己的生成器提供画面，不扫描其他仓库的 MP4。将视频放到目录里不会注册设备或建立授权。

| 场景 | 插件机位或输入 | 模拟器对应文件 | 是否需要绑定 |
| --- | --- | --- | --- |
| P0 人员检测 | 互动演示 `S1/D1/C1` | `person-present.jpg`、`person-absent.jpg` | 互动演示和回环脚本自动选图，正式站点按真实通道授权 |
| 三路机器人检索 | 北门 `north`、实验室 `studio`、南厅 `south` | `robot-<机位>.mp4` | 由 [fixtures.py](plugins/synthetic-vision/fixtures.py) 生成，启用插件后使用，不填五机位映射 |
| 五机位演练 | A 北门 `north`、B 实验室 `studio`、C 西廊 `west`、D 广场 `plaza`、E 东门 `east` | `route-amber-<机位>.mp4` 和 `route-navy-<机位>.mp4` | [人物演练](plugins/synthetic-vision/FACE-ROUTE.md)使用两组角色。[任务片源](plugins/synthetic-vision/task_fixture.py)使用橙衣组，平台任务需另配映射 |
| 几何与天眼固定样例 | 几何人形、头像及固定回放 | `person-shape`、`face-shape`、`tianyan-*` | 独立素材，不占 P0 或五机位任务名额 |

只有使用 [compose.vision-tasks.yml](deploy/single-site/compose.vision-tasks.yml) 的旧任务演练时，才需要给这个流程设置 `VOG_VISION_FIXTURE_BINDINGS`。先在平台设备列表核实每个机位对应的已登记设备和通道。按 `north=设备国标编码:通道国标编码` 填写，其他机位用英文逗号连接。两个编码都必须为 20 位数字，别名和设备通道组合分别唯一。不要填 `S1`、`D1`、`C1`、文件名或显示名称。未配置或在平台查不到的通道不会进入任务。另按该覆盖文件设置 `VOG_VISION_PERSON_WEIGHTS_FILE` 指向本机可信的 YOLO11n 权重，不能拿 P0 的姿态模型代替。需要地图时另核对位置上报与坐标系。

## 普通常驻站点的启动顺序

每个仓库在自己的终端里运行。只看登录和管理页面时，完成前两步即可。

| 顺序 | 启动内容 | 本机入口 |
| --- | --- | --- |
| 1 | Redis 与本仓库后端 | Redis `6379/0`，HTTP `19818`，SIP 服务端 `19060`、客户端 `19061` |
| 2 | [管理端 web-antd](https://github.com/lunasaw/voglander-vben-frontend/blob/dev/STARTUP.md) | `http://127.0.0.1:19666`，代理到 `19818` |
| 3 | [设备模拟器](https://github.com/lunasaw/device-simulator/blob/dev/STARTUP.md) | `http://127.0.0.1:19090`，国标上级指向 `127.0.0.1:19060` |
| 4 | 按需启用人员检测 | 后端按需拉起本机 worker，使用 Unix socket |

[SIP](https://github.com/lunasaw/gb28181-proxy/blob/dev/STARTUP.md)、[ZLM Starter](https://github.com/lunasaw/zlm-spring-boot-starter/blob/dev/STARTUP.md) 和 [ONVIF](https://github.com/lunasaw/Onvif-Proxy/blob/dev/STARTUP.md) 由 Maven 引入。只使用已发布依赖时不用启动三个 SDK 工程。ONVIF 独立测试服务另选。

## 1. 编译与 Redis

以下操作用于保留数据的普通站点。准备 JDK 17、Maven 3.9+、Redis、Bash、OpenSSL。Mac 默认使用 zsh，先执行 `bash` 再粘贴后面的命令。

**新机器的 Maven 仓库**　构建直接使用[根 POM](pom.xml)指定的同版 SIP SDK、国标客户端、服务端与网关 BOM。首次编译需要能访问 Maven Central，无需检出 Sip-Proxy、另行执行 `mvn install` 或复制旧机的 `.m2`。若公司镜像尚未同步新版本，请在同步后用 `mvn -U` 重试原构建命令。

在仓库根目录执行。命令只编译应用，跳过测试。内置媒体引擎面向 macOS arm64，详见[内置 ZLM 说明](docs/development/embedded-zlm-package.md)。

```bash
export JAVA_HOME="$(/usr/libexec/java_home -v 17)"
export PATH="$JAVA_HOME/bin:$PATH"
java -version
mvn -version
mvn -B -pl voglander-web -am -Pembedded-zlm -DskipTests -Dgpg.skip=true -Dmaven.compiler.release=17 package
test -s voglander-web/target/embedded/voglander.jar
redis-cli -h 127.0.0.1 -p 6379 ping
```

预期返回 `PONG`。新开发机没有 Redis 进程时，在单独终端运行 `redis-server --bind 127.0.0.1 --port 6379` 并保持运行。已有站点沿用自己的 Redis 参数，避免共用其他环境的数据。

## 2. 首次启动新站点

**已有站点跳过这一节。** 下方使用独立的 `$HOME/.voglander/local-dev` 存放库、设置和凭据，和仓库目录中的 `app.db` 相互独立。只执行一次，保留随机密钥。先在密码管理器生成并保存至少 16 位的管理员口令，在 Bash 提示时输入。

```bash
(
  set -eu
  umask 077
  SITE="$HOME/.voglander/local-dev"
  mkdir -p "$HOME/.voglander"
  mkdir -m 700 "$SITE"
  openssl rand -hex 32 > "$SITE/jwt-secret"
  openssl rand -hex 32 > "$SITE/zlm-secret"
  while true; do
    read -r -s -p '初始管理员口令 ' admin
    printf '\n'
    if test "${#admin}" -ge 16; then break; fi
    echo '口令至少 16 位，请重新输入。' >&2
  done
  printf '%s' "$admin" > "$SITE/admin-password"
)
```

## 3. 启动与再次启动

每次从本仓库根目录执行。命令显式绑定本机端口和绝对数据库路径。未传这些参数时，原生后端默认是 `8181`、SIP `5060/5061` 和工作目录下的 `app.db`。

```bash
(
  set -eu
  umask 077
  SITE="$HOME/.voglander/local-dev"
  JAR="$(pwd -P)/voglander-web/target/embedded/voglander.jar"
  test -s "$JAR"
  cd "$SITE"
  export VOG_JWT_SECRET VOG_ZLM_SECRET VOG_ADMIN_PASSWORD
  VOG_JWT_SECRET=$(cat jwt-secret)
  VOG_ZLM_SECRET=$(cat zlm-secret)
  VOG_ADMIN_PASSWORD=$(cat admin-password)
  if test -f "$HOME/.voglander/vision-p0/vision.yml"; then
    export SPRING_CONFIG_ADDITIONAL_LOCATION="file:$HOME/.voglander/vision-p0/vision.yml"
    export YOLO_OFFLINE=true PYTORCH_ENABLE_MPS_FALLBACK=0
  fi
  exec java "-Duser.home=$SITE" -jar "$JAR" \
    --spring.profiles.active=prod,repo,inte --server.address=127.0.0.1 --server.port=19818 \
    --voglander.site-id=voglander-local \
    '--voglander.bootstrap.admin-password=${VOG_ADMIN_PASSWORD}' \
    '--local.zlm.secret=${VOG_ZLM_SECRET}' \
    --local.sip.enable=true --local.sip.enable-log=false \
    --local.sip.server.ip=127.0.0.1 --local.sip.server.port=19060 --sip.server.listen-ip=127.0.0.1 \
    --local.sip.client.ip=127.0.0.1 --local.sip.client.domain=127.0.0.1 \
    --local.sip.client.port=19061 --sip.client.listen-ip=127.0.0.1 \
    --spring.data.redis.host=127.0.0.1 --spring.data.redis.port=6379 --spring.data.redis.database=0 \
    "--spring.datasource.dynamic.datasource.master.url=jdbc:sqlite:$SITE/app.db?journal_mode=WAL&busy_timeout=5000&foreign_keys=on&transaction_mode=IMMEDIATE"
)
```

另开终端执行 `curl -fsS http://127.0.0.1:19818/api/v1/health`，确认 `data.status` 为 `UP`。为 `DEGRADED` 时按 `data.components` 检查数据库、Redis 或媒体节点。停止后端按 Ctrl+C，仅关闭自己启动的 Redis。

## 4. 首次登录和机位

- 在管理端以 `admin` 和首次设置的口令登录。改密后沿用新密码。此命令不启用 Compose 离线示例，也不创建验收用的四个账号、模板授权、任务或事件。
- 在「业务设置」核对国标服务端口 `19060`、平台编码和 SIP 口令。已有设置优先。把相同信息填到模拟器的外部上级，完成注册和目录同步。不要把网页登录密码当作 SIP 口令。
- 支持的 Apple 芯片 Mac 上，开启 ZLM 和 Hook 后，普通站点未保存过开关时默认启动内置 ZLM。已有站点沿用保存的开关，手动关闭后重启仍然关闭。只用外部节点的新站点可传 `--local.zlm.embedded.auto-start=false`。使用内置节点时，确认 `zlm-embedded` 为 `RUNNING`，HTTP `28082`、RTSP `28554`。先核实设备在线、能点播和截图，再启动检测。
- 需要人员检测时，先在后端根目录执行 `uv run --no-project --python 3.11.16 python -B scripts/backend-regression/vision_mac.py --prepare-model`。按[单节点人员检测指南](deploy/single-site/VISION-RUNTIME.md)第 2、3 节准备 Python 和 worker。若输出路径与指南中的 `../yolo/yolo26n-pose.pt` 不同，`cp` 的源文件使用输出路径。再重跑本页第 3 节。管理员发布模板，给操作员和复核员分别授予同一通道的使用和复核权限。首次有效帧建立基线，之后才会产生变化事件。

## 已有站点与隔离验收

原工作站使用 [gb-local.py](docs/development/gb-local-integration.md) 时，保留原仓库、原库和原有运行账号。先按[原站点库检查](deploy/single-site/VISION-RUNTIME.md#确认原站点库)核对数据，再使用原启动入口。该脚本依赖预先准备的目录。

若要复现已验收的 **ImageAccessGrant → Runtime → 事件原图**，按[本机联调说明](docs/acceptance/vision/macos-mps-yolo.md)选择 `--product`。它从另一个仓库调用模拟器的 `scripts/vision-zlm-smoke.sh`，自动使用已提交的有人、无人照片并独立启动临时数据库、Redis 和回环媒体服务。结束后停止，不会向上面的常驻站点写入账号、设备或证据。
