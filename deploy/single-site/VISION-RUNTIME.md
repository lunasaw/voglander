# 单节点部署人员检测（macOS Apple Silicon）

新机器先按[后端独立启动](../../STARTUP.md)初始化站点。管理端和模拟器分别从自己的仓库启动，端口和入口见同页。已有站点可直接按下文配置。

本页适用于已能登录、点播和截图的 Voglander 单站点。启用后，操作员可在「视觉与地图 → 人员检测」选择一个通道，每 5 秒采样一次。首次有效结果建立基线，之后只记录有人与无人之间的变化。

一台 Mac 运行一个后端 JVM，由它按需启动同机 Python worker。内置任务依次执行 ZLM 截图、图片入库、YOLO 推理和事件上报。管理员还可以在推理和上报之间加入置信度筛选。后端用短期 `ImageAccessGrant` 读取图片，通过 Unix 域套接字（UDS）把图像交给 worker 在 Apple MPS 上推理。部署时无需为 worker 开放网络端口、挂载图片目录或配置永久读图令牌。

## 1. 确认版本和站点条件

2026-12-30 的 P0 已合入后端 `dev` / `master` 和前端 `dev` / `main`。以下是首次验收时的历史版本。要使用内置 ZLM 默认启动和管理员完整权限，请拉取后端 `master`、管理端 `main` 和模拟器 `master` 的最新代码。后端 `723c5a09` 仅含 LiteFlow Runtime，缺少本页的模板授权和任务管理入口。

| 制品 | 配套合入提交 | 构建方式 |
| --- | --- | --- |
| 后端 `voglander` | `747e97a079ea8e414c0a6e7d6153487d504a4d55` | JDK 17、Maven，按[内置 ZLM 安装包流程](../../docs/development/embedded-zlm-package.md)构建 JAR |
| 管理端 `voglander-vben-frontend` | `a7efca50a988fa912d3b53a66d1213bea228db2d` | Node.js 22.22.3、pnpm 11.16.0，仓库根目录依次执行 `pnpm install --frozen-lockfile` 和 `pnpm build:antd`，取 `apps/web-antd/dist` |

两仓分别用 `git rev-parse HEAD` 核对版本。真机验收使用后端 `0133ba84`、前端 `4b7164c2`，在隔离环境用设备模拟器内置的 ZLMediaKit、真实 JPEG 和 `yolo26n-pose.pt` 完成。现场需另查摄像头和媒体节点。Linux 容器、CUDA、批量并发不在本次验证范围。

### 端口和数据目录

**本机联调使用第一行**。浏览器访问 `http://127.0.0.1:19666/vision/pipeline`，管理端将 `/api` 请求代理到 `127.0.0.1:19818`。静态文件部署由站点反向代理决定入口端口。切换启动方式前，先核对数据源、媒体节点和登录站点。

| 启动方式 | 管理端 → 后端 HTTP | Redis | SQLite 与本地图片 |
| --- | --- | --- | --- |
| [本机启动器](../../scripts/gb-local.py) + web-antd 开发服务 | `19666 → 19818` | `127.0.0.1:6379/0` | 后端仓库根的 `app.db`，运行账号的 `~/.voglander/images` |
| 直接运行 JAR，未覆盖 `prod,repo,inte` 配置 | 不启动前端，后端 `8181` | `127.0.0.1:6379/0` | JVM 工作目录的 `app.db`，同上图片目录 |
| [单站点 Compose](README.md) | 宿主机 `8080` → 容器内 `media:18181` | 容器内 `127.0.0.1:16379` | `app-data` 卷的 `/data/app.db`、`/data/.voglander/images` |
| [隔离验收](../../docs/acceptance/vision/macos-mps-yolo.md) 的 `--product` | 测试进程监听回环随机端口，无常驻前端 | 临时回环端口 | 每次独立的 `chain.db` 和 `images/`，不会写入站点库 |

- **国标**　本机启动器使用 `19060` 服务端、`19061` 客户端（TCP/UDP）。裸 JAR 配置为 `5060`、`5061`。已保存的 `~/.voglander/sip-settings` 中服务端口优先，使用启动器前在业务设置核对 `19060`。Compose 默认只发布 SIP `5060/UDP`。
- **媒体**　本机启用内置节点 `zlm-embedded` 后，HTTP `28082`、RTSP `28554`、RTMP `21935`、WebRTC `28000`、RTP `21000` 和动态 RTP `32000–32063`。支持的 Apple 芯片 Mac 开启 ZLM 与 Hook 后，首次启动默认开启内置节点，已有站点保留已保存的开关。在业务设置确认 `RUNNING`。裸 JAR 的 `local.zlm.port=8082` 指向外部节点。模拟器控制台 `19090` 及其媒体端口见[本机联调端口表](../../docs/development/gb-local-integration.md#启动重启和检查)。
- **推理**　本页仅使用 `$HOME/.voglander/vision-p0/run/worker.sock`。容器内 `18889` 属于[合成检索插件](../../plugins/synthetic-vision/README.md)，本机人员检测无需连接它。

### 首次启用会有哪些数据

| 对象 | 初始状态及操作 |
| --- | --- |
| 账号与授权 | 使用已有站点管理员 `admin`（启用的账号 ID 1）。管理员无需给自己授权。如需分角色操作，再准备两个启用账号分别做操作员和复核员。隔离验收创建的账号不会带入站点 |
| 设备与通道 | 本机启动器沿用站点库，默认不补离线示例。必须接入一条能实际截图的在线通道。Compose 中的离线启动示例、合成检索的三个机位均不能直接充当该通道 |
| 模板与任务 | 新库首次开启 Runtime 后「人员出现检测」待发布，无通道授权、任务或变化事件。管理员发布并按账号与通道授权后，操作员才能预览和启动 |
| 检测结果 | 置信度阈值 `0.65`，采样间隔 `5` 秒，`maxFrames=0` 持续运行。普通帧默认保留 `900` 秒，首帧只建立基线。预览不写入正式任务和事件 |

### 确认原站点库

从工作区根目录、后端仓库、`voglander-web/` 分别执行 `java -jar`，相对路径 `app.db` 会落到三个位置。换工作树也可能创建空库。先在原后端仓库根目录执行下面的只读检查，核对路径和数量。自定义数据源请换成实际 SQLite 绝对路径。

```bash
(
  set -eu
  DB="$(pwd -P)/app.db"
  test -s "$DB" || { echo "未找到原站点库，请核对运行目录" >&2; exit 1; }
  sqlite3 -readonly -header -column "$DB" <<'SQL'
PRAGMA database_list;
SELECT (SELECT count(*) FROM tb_device) AS devices,
       (SELECT count(*) FROM tb_device_channel) AS channels,
       (SELECT count(*) FROM tb_user) AS accounts;
SELECT name FROM sqlite_master WHERE type='table'
  AND name IN ('tb_vision_template_grant','tb_vision_pipeline_task');
SQL
)
```

旧库首次升级前可能查不到这两张表。启用 P0 后重新检查，应能看到两张表，原账号与设备仍在。不要为找回数据直接复制或覆盖正在运行的库。

- **基础服务**　沿用能登录的站点、Redis 和持久化 SQLite。选一条设备与通道均在线的流，先确认点播和截图可用。ZLM 必须能访问直播地址并通过 FFmpeg 执行 `getSnap`，返回实际画面的 JPEG。仅有 HTTP 200 或默认占位图无法证明截图成功。
- **数据保护**　启用前保留原 JAR、前端、启动参数和配置，对 SQLite 与图片目录做一致备份。保留原数据源、图片目录和存储节点标识，确认可写且空间充足。
- **部署方式**　后端与 worker 用同一普通系统账号原生运行。无需启动合成分析容器、配置旧插件令牌或手工启动 worker。点播和录像的 Docker 部署另见[单站点指南](README.md)。

## 2. 准备 Python 和模型

第 2、3 步用后端运行账号在后端候选仓库根目录执行。例子使用 `uv` 和验收时的 ARM64 Python 3.11.16，假定可信权重已放在 `../yolo/yolo26n-pose.pt`。如本机没有对应解释器，先用 `uv python install 3.11.16` 准备。

以下命令用于首次安装。已有部署请保留整套文件，尤其是发布时的原始清单。路径使用绝对真实路径，避开软链接和过长的 socket 路径。

```bash
(
  set -eu
  umask 077
  V="$HOME/.voglander/vision-p0"
  mkdir -p "$HOME/.voglander"
  mkdir -m 700 "$V"
  BASE_PY=$(uv python find --managed-python 3.11.16)
  "$BASE_PY" -m venv --copies --without-pip "$V/venv"
  PY="$V/venv/bin/python"
  test -x "$PY" && test ! -L "$PY" || exit 1
  uv pip install --python "$PY" 'torch==2.16.0' 'torchvision==0.29.2' 'Pillow==13.0.0' 'ultralytics==8.4.265'
  PYTORCH_ENABLE_MPS_FALLBACK=0 YOLO_OFFLINE=true "$PY" -I -B -c '
import torch, ultralytics, PIL
assert torch.backends.mps.is_available() and torch.ones(1, device="mps").device.type == "mps"
print("MPS OK", torch.__version__, ultralytics.__version__)'
)
```

看到 `MPS OK` 后再继续。这里使用 PyTorch 的 `.pt` 权重。Core ML 的 `.mlpackage`、旧演练用的 `yolo11n.pt` 和 CPU 测试配置均不适用。

## 3. 校验文件并生成启动配置

下面的脚本复制[实时 worker](../../plugins/vision-runtime/realtime_worker.py)和权重，按验收候选的 SHA-256 校验，再生成五字段清单和独立的 Spring 配置。任何摘要不符都应停下核对来源。已发布模板绑定三份文件的摘要，改动清单空格或换行也会使校验失败。

```bash
(
  set -euo pipefail
  umask 077
  V="$HOME/.voglander/vision-p0"
  mkdir -m 700 "$V/run" "$V/artifacts"
  A="$V/artifacts"
  cp plugins/vision-runtime/realtime_worker.py "$A/realtime_worker.py"
  cp ../yolo/yolo26n-pose.pt "$A/yolo26n-pose.pt"
  worker=c4b9ae5cc3df4c95570b3bf01468c1c07f91082a42681f434f2609acf673539b
  model=eb3bb8268828aeaf515cec23a4bfafd793944a86fe9af94ba7823609c14522a9
  cd "$A"
  printf '%s  %s\n' "$worker" realtime_worker.py "$model" yolo26n-pose.pt | shasum -a 256 -c -
  printf '{"id":"lunasaw.yolo-person","version":"1.0.0","profile":"py311-mps-yolo-pose","bundleSha256":"%s","modelAssetSha256":"%s"}' \
    "$worker" "$model" > plugin.json
  manifest=$(shasum -a 256 plugin.json | awk '{print $1}')
  cat > "$V/vision.yml" <<YAML
voglander:
  task:
    enabled: true
    runtime-enabled: true
  vision-runtime:
    enabled: true
    python:
      enabled: true
      transport: uds
      socket: "$V/run/worker.sock"
      python-executable: "$V/venv/bin/python"
      worker-script: "$A/realtime_worker.py"
      manifest-path: "$A/plugin.json"
      model-path: "$A/yolo26n-pose.pt"
      profile: py311-mps-yolo-pose
      accelerator: mps
      plugin-id: lunasaw.yolo-person
      plugin-instance-id: yolo-person-default
      plugin-version: "1.0.0"
      model-asset-id: yolo26n-pose
      bundle-sha256: "$worker"
      model-asset-sha256: "$model"
      manifest-sha256: "$manifest"
      job-timeout: 50s
      max-restarts-per-minute: 6
YAML
)
```

确认两个文件均显示 `OK`，且 `vision.yml` 已生成。不要设置 `worker-command`。Java 会校验制品、启动解释器并管理 socket。其父目录必须归运行账号所有且权限为 `0700`，启动前 socket 路径必须空闲。

## 4. 加载配置并启动

启用任务调度也会处理站点其他到期业务任务，先检查已有待执行任务。在切换窗口停掉原后端，保留站点参数和密钥注入方式。以下两种启动方式选一种。

### 已安装本机启动器

在**原后端仓库根目录**操作。备份旧包后，将已核对的 P0 JAR 放到 `.gb-local/voglander.jar`。更新源码或执行 Maven 打包不会自动更新这个文件。下面按默认 SQLite 路径检查安装包、站点库和配置，再只启动后端。若设置过 `SPRING_DATASOURCE_DYNAMIC_DATASOURCE_MASTER_URL`，把下面的文件检查改为该数据源对应的实际路径。

```bash
(
  set -eu
  test -s app.db || { echo "未找到原站点库" >&2; exit 1; }
  test -s "$HOME/.voglander/vision-p0/vision.yml" || { echo "未找到 vision.yml" >&2; exit 1; }
  unzip -tqq .gb-local/voglander.jar \
    BOOT-INF/classes/io/github/lunasaw/voglander/web/api/vision/pipeline/VisionTemplateController.class
  export YOLO_OFFLINE=true PYTORCH_ENABLE_MPS_FALLBACK=0
  export SPRING_CONFIG_ADDITIONAL_LOCATION="${SPRING_CONFIG_ADDITIONAL_LOCATION:+$SPRING_CONFIG_ADDITIONAL_LOCATION,}file:$HOME/.voglander/vision-p0/vision.yml"
  python3 -B scripts/gb-local.py start vog
  python3 -B scripts/gb-local.py status vog
)
```

预期显示 `vog 19818 UP`。启动器对已有监听只做检查，不会替换在运行的 JAR。将上述环境变量保存在本机服务启动配置中，后续重启也要加载。前端在**配套前端仓库根目录**执行 `pnpm dev:antd`，先确认 `19666` 没有被其他工作树占用。已使用静态文件的站点继续走原代理。

### 直接运行 JAR

以下示例按本机端口约定启动，假定原运行目录含 `app.db` 和已更新的 `voglander.jar`。显式指定库路径，防止误建空库。自行托管的站点保留原数据源、监听地址、端口和站点标识，并将管理端代理指向实际后端。

```bash
(
  set -eu
  DB="$(pwd -P)/app.db"
  test -s "$DB" || { echo "未找到原站点库" >&2; exit 1; }
  unzip -tqq ./voglander.jar \
    BOOT-INF/classes/io/github/lunasaw/voglander/web/api/vision/pipeline/VisionTemplateController.class
  export YOLO_OFFLINE=true PYTORCH_ENABLE_MPS_FALLBACK=0
  java -jar ./voglander.jar --spring.profiles.active=prod,repo,inte \
    --server.port=19818 --voglander.site-id=voglander-local \
    --local.sip.server.port=19060 --local.sip.client.port=19061 \
    --spring.data.redis.host=127.0.0.1 --spring.data.redis.port=6379 --spring.data.redis.database=0 \
    "--spring.datasource.dynamic.datasource.master.url=jdbc:sqlite:$DB?journal_mode=WAL&busy_timeout=5000&foreign_keys=on&transaction_mode=IMMEDIATE" \
    "--spring.config.additional-location=${SPRING_CONFIG_ADDITIONAL_LOCATION:+$SPRING_CONFIG_ADDITIONAL_LOCATION,}file:$HOME/.voglander/vision-p0/vision.yml"
)
```

### 启动后核对

- 本机直连 `http://127.0.0.1:19818/api/v1/health` 和代理 `http://127.0.0.1:19666/api/api/v1/health` 均应返回 `data.status=UP`。若为 `DEGRADED`，查看 `data.components` 中的数据库、Redis 等依赖。另查媒体节点在线状态和实际截图。
- 开启 `voglander.vision-runtime.enabled` 后，SQLite 按顺序补齐视觉运行时、模板、草稿和[画布与任务标签](../../sql/migration/sqlite/1.0.65-vision-template-canvas.sql)的表。使用外部数据库时，先备份并核对对应的[迁移目录](../../sql/migration)，在 1.0.60、1.0.63 和 1.0.64 之后执行 1.0.65 的 [MySQL](../../sql/migration/mysql/1.0.65-vision-template-canvas.sql) 或 [PostgreSQL](../../sql/migration/postgresql/1.0.65-vision-template-canvas.sql) 增量。已有库不要重放全量脚本。
- 部署配套的管理端静态文件。保持同源代理，保留 `Authorization`，只去掉最外层 `/api`。浏览器请求 `/api/api/v1/vision/pipeline-templates` 时，后端应收到 `/api/v1/vision/pipeline-templates`。禁止缓存预览和原图。
- 以站点管理员身份重新登录，打开「视觉与地图 → 人员检测」（`/vision/pipeline`）。首次预览或执行才会启动 worker，启动后暂时没有 `worker.sock` 属正常现象。

### 编辑 LiteFlow 插件画布

1. 站点管理员在「视觉与地图 → 人员检测」选择当前发布版，创建升级草稿或复制为独立模板。草稿继承原图、阈值和位置。历史发布版只读，已有任务和证据仍关联原发布版。
2. 打开草稿画布，拖动节点，按截图、图片入库、人员检测和事件上报的顺序连线。可在检测与上报之间接入一个置信度筛选器。检测阈值默认 0.65，筛选阈值默认 0.85。筛选仅将已有的低分有人观测改为无人，等于阈值时保留原判断。无效观测按执行失败处理。
3. 空图、缺节点或断线可暂存。发布前须连接完整，若已直连检测和上报，请删除未使用的筛选器。保存会使上次校验与试运行失效，移动位置也需要重新校验。旧表单修改名称和检测阈值时保留画布与独立筛选阈值。版本冲突后重读再编辑。
4. 校验后试运行，再确认发布。试运行使用配置项 `voglander.vision-runtime.trial.empty-jpeg` 和 `voglander.vision-runtime.trial.person-jpeg` 指定的绝对路径。请使用本机可读、受控的普通 JPEG 文件，避免符号链接。按无人、有人、无人顺序应产生出现和离开两次变化。缺样本时不能试运行，阈值过高时请检查样本分数，修改后重新保存和校验。试运行不会创建正式任务或写入事件。
5. 新版本需另行授权。旧授权只作用于原版本。升级前若需要回退，请保留旧程序、兼容的已发布模板、配置和数据库备份。旧程序无法执行带筛选器的版本，回退前应停止受影响的任务并按备份方案恢复兼容版本，保留新增表和历史记录。

### 按模板和通道编排任务

选择有使用权的当前模板和在线通道，逐路预览并启动。每个通道独立反馈结果，失败时只重试受影响的通道。启动结果不确定时沿用同一请求标识。若任务已启动而标签保存失败，只重试整理操作，避免重复启动。

任务共享一个分组和最多 8 个有序标签。分组最多 32 个字符，单个标签为 1 到 20 个字符，按 Unicode 码点计算，区分大小写。未整理的历史任务默认未分组且无标签。任务列表可将模板版本、分组、单个标签和任务 ID 组合筛选，先按权限和条件过滤，再分页。仅复核者只读。有管理权限的账号也可整理已结束的任务。清空标签或分组仍保留整理版本，其他人已保存时请先重读，批量启动不会覆盖复用任务上已有的整理结果。

## 5. 用一个通道核验

| 操作 | 应看到的结果 |
| --- | --- |
| 站点管理员发布「人员出现检测」，点「添加授权」，给同一设备通道的两个账号分别勾选「使用模板」和「复核事件」 | 重新进入仍能看到授权。管理员可直接使用模板，查看全部通道和任务，预览、启动、暂停、恢复和停止检测，并复核所有变化事件与原图 |
| 操作员具备 `Device:Device:Query`、`Device:Cmd:Live`、`Image:Collection:Create`，点「新建检测任务 → 预览画面」 | 显示实际画面和单帧判断。预览不创建任务、基线或事件 |
| 点「启动检测」并刷新任务，依次保持有人、无人、有人，每次等「最近有效分析」更新再切换 | 同一任务首次有人时无事件，后续产生两次变化。同一账号重试同一请求仍只有一个任务 |
| 操作员暂停、恢复，最后停止。复核员在该任务点「变化事件 → 查看原图」 | 暂停允许在途帧完成，恢复后沿用基线。停止后仍可查看两张对应原图。仅有使用权的账号不能复核 |
| 管理员撤销复核授权，复核员刷新事件 | 再次请求被拒绝（403），已显示的原图清空。未授权账号不能进入该页面 |

**重启检查**可在停止任务前做。保持画面不变，正常重启同一站点后端，等待新进程接管原任务并更新分析时间。任务 ID 和历史原图应保留，相同状态不重复发事件。成功转为事件证据的图片不按普通帧清理。

**撤销使用权**会取消该账号在对应模板和通道上的活动任务，包括暂停中的任务。在途结果不得再产生新事件。重新授权后需重新启动检测。

## 排障与回退

| 现象 | 先查哪里 |
| --- | --- |
| 首页能打开，登录或 API 报 502 | 查 `19818` 是否监听，确认后端没有落在 `8181`，再核对 `19666` 的代理目标 |
| 登录后设备、模板或历史突然为空 | 核对后端进程工作目录、实际数据源、运行账号和图片根目录。Compose 另查项目名与 `app-data` 卷，勿先重新初始化 |
| 没有菜单或接口 404 | 核对两端版本、Runtime 开关、代理路径和账号授权。旧的 `voglander.vision.enabled` 只开启旧流程 |
| 发布失败或 `VISION_PLUGIN_PIN_INVALID` | 比对 worker、权重和清单的原始字节摘要，检查实际路径、文件权限和插件标识。优先恢复发布时的原件 |
| 预览不可用或任务降级 | 先查 ZLM 截图与 FFmpeg，再查 MPS 自检、解释器是否为软链接、socket 目录归属和旧进程。不要删除在用 socket。失败帧不能作为无人结果 |
| 预览成功但任务一直「已受理」 | 核对 `voglander.task.enabled`、`voglander.task.runtime-enabled`、Redis 和任务调度 |
| 启动返回 409 | 确认设备和通道在线，并检查同一模板、同一通道是否已有另一账号的活动任务 |
| 原图准备中或无法读取 | 等证据保留完成后刷新。403 查复核授权，409 表示仍在准备，410 表示已过期。检查图片目录、存储节点和剩余空间，勿直接公开资产目录 |

**回退时**由任务所有者先停止检测并确认「已停止」，再停后端。撤掉新增配置文件引用，恢复原启动环境和配套前后端。保留 SQLite、图片和已发布制品，勿手工删表或只回滚数据库。若需恢复备份，先核对备份后新增的任务与证据。

如需在隔离环境重现验收，按 P0 后端候选中的[macOS 本机人员检测联调](../../docs/acceptance/vision/macos-mps-yolo.md)准备模拟器、权重和测试素材，选用 `--product` 场景。脚本使用临时库、Redis 和模拟器，运行结束后关闭相关进程，不会给现有站点创建模板或账号。
