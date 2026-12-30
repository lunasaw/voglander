# 单节点部署人员检测（macOS Apple Silicon）

本页适用于已能登录、点播和截图的 Voglander 单站点。启用后，操作员可在「视觉与地图 → 人员检测」选择一个通道，每 5 秒采样一次。首次有效结果建立基线，之后只记录有人与无人之间的变化。

一台 Mac 运行一个后端 JVM，由它按需启动同机 Python worker。正式任务依次执行 ZLM 截图、图片入库、YOLO 推理和事件上报。后端用短期 `ImageAccessGrant` 读取图片，通过 Unix 域套接字（UDS）把图像交给 worker 在 Apple MPS 上推理。部署时无需为 worker 开放网络端口、挂载图片目录或配置永久读图令牌。

## 1. 确认版本和站点条件

2026-12-30 的 P0 验收使用以下配套版本。后端 `723c5a09` 已包含 LiteFlow Runtime，单独使用该版本没有本页的模板授权和任务管理入口。

| 制品 | 验收候选 | 构建方式 |
| --- | --- | --- |
| 后端 `voglander` | `codex/vision-p0-backend` · `0133ba846f75bb9173c57e42b2d9239f5a084ace` | JDK 17、Maven，按[内置 ZLM 安装包流程](../../docs/development/embedded-zlm-package.md)构建 JAR |
| 管理端 `voglander-vben-frontend` | `codex/vision-p0-frontend` · `4b7164c2fb3e10c9cd40d997eccf36aad8530010` | Node.js 22.22.3、pnpm 11.16.0，仓库根目录依次执行 `pnpm install --frozen-lockfile` 和 `pnpm build:antd`，取 `apps/web-antd/dist` |

两仓分别用 `git rev-parse HEAD` 核对版本。验收在隔离环境用设备模拟器内置的 ZLMediaKit、真实 JPEG 和 `yolo26n-pose.pt` 完成。现场需另查摄像头和媒体节点。Linux 容器、CUDA、批量并发不在本次验证范围。

- **基础服务**　沿用能登录的站点、Redis 和持久化 SQLite。选一条设备与通道均在线的流，先确认点播和截图可用。ZLM 必须能访问直播地址并通过 FFmpeg 执行 `getSnap`，返回实际画面的 JPEG。仅有 HTTP 200 或默认占位图无法证明截图成功。
- **数据保护**　启用前保留原 JAR、前端、启动参数和配置，对 SQLite 与图片目录做一致备份。默认数据库为工作目录的 `app.db`，本地图片默认在运行账号的 `~/.voglander/images`。已有站点保留原数据源、图片目录和存储节点标识，确认可写且空间充足。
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

启用任务调度也会处理站点其他到期业务任务，先检查已有待执行任务。在切换窗口停掉原后端，保持原工作目录、运行账号、站点参数和密钥注入方式。将以下环境变量和配置文件加入**原启动命令**。示例假设候选 JAR 已放在原运行目录，站点配置由原环境提供。

```bash
export YOLO_OFFLINE=true
export PYTORCH_ENABLE_MPS_FALLBACK=0
java -jar ./voglander.jar --spring.profiles.active=prod,repo,inte \
  --spring.config.additional-location="file:$HOME/.voglander/vision-p0/vision.yml"
```

- 已使用 `spring.config.additional-location` 时，把文件位置用逗号追加到原列表。保留原监听地址、端口及站点配置。
- P0 后端在启用 `voglander.vision-runtime.enabled` 时自动执行 SQLite 增量迁移，包含 `1.0.63-vision-template.sql`。外部 MySQL 或 PostgreSQL 需按相应库的[迁移目录](../../sql/migration)补齐版本，本页只覆盖 SQLite。
- 部署配套的管理端静态文件。保持同源代理，保留 `Authorization`，只去掉最外层 `/api`。浏览器请求 `/api/api/v1/vision/pipeline-templates` 时，后端应收到 `/api/v1/vision/pipeline-templates`。禁止缓存预览和原图。
- 以站点管理员身份重新登录，打开「视觉与地图 → 人员检测」（`/vision/pipeline`）。首次预览或执行才会启动 worker，启动后暂时没有 `worker.sock` 属正常现象。

## 5. 用一个通道核验

| 操作 | 应看到的结果 |
| --- | --- |
| 站点管理员发布「人员出现检测」，点「添加授权」，给同一设备通道的两个账号分别勾选「使用模板」和「复核事件」 | 重新进入仍能看到授权。管理权限本身不授予使用或复核权 |
| 操作员具备 `Device:Device:Query`、`Device:Cmd:Live`、`Image:Collection:Create`，点「新建检测任务 → 预览画面」 | 显示实际画面和单帧判断。预览不创建任务、基线或事件 |
| 点「启动检测」并刷新任务，依次保持有人、无人、有人，每次等「最近有效分析」更新再切换 | 同一任务首次有人时无事件，后续产生两次变化。同一账号重试同一请求仍只有一个任务 |
| 操作员暂停、恢复，最后停止。复核员在该任务点「变化事件 → 查看原图」 | 暂停允许在途帧完成，恢复后沿用基线。停止后仍可查看两张对应原图。仅有使用权的账号不能复核 |
| 管理员撤销复核授权，复核员刷新事件 | 再次请求被拒绝（403），已显示的原图清空。未授权账号不能进入该页面 |

**重启检查**可在停止任务前做。保持画面不变，正常重启同一站点后端，等待新进程接管原任务并更新分析时间。任务 ID 和历史原图应保留，相同状态不重复发事件。普通帧默认保留 900 秒，成功转为事件证据的图片不按普通帧清理。

**撤销使用权**会取消该账号在对应模板和通道上的活动任务，包括暂停中的任务。在途结果不得再产生新事件。重新授权后需重新启动检测。

## 排障与回退

| 现象 | 先查哪里 |
| --- | --- |
| 没有菜单或接口 404 | 核对两端版本、Runtime 开关、代理路径和账号授权。旧的 `voglander.vision.enabled` 只开启旧流程 |
| 发布失败或 `VISION_PLUGIN_PIN_INVALID` | 比对 worker、权重和清单的原始字节摘要，检查实际路径、文件权限和插件标识。优先恢复发布时的原件 |
| 预览不可用或任务降级 | 先查 ZLM 截图与 FFmpeg，再查 MPS 自检、解释器是否为软链接、socket 目录归属和旧进程。不要删除在用 socket。失败帧不能作为无人结果 |
| 预览成功但任务一直「已受理」 | 核对 `voglander.task.enabled`、`voglander.task.runtime-enabled`、Redis 和任务调度 |
| 启动返回 409 | 确认设备和通道在线，并检查同一模板、同一通道是否已有另一账号的活动任务 |
| 原图准备中或无法读取 | 等证据保留完成后刷新。403 查复核授权，409 表示仍在准备，410 表示已过期。检查图片目录、存储节点和剩余空间，勿直接公开资产目录 |

**回退时**由任务所有者先停止检测并确认「已停止」，再停后端。撤掉新增配置文件引用，恢复原启动环境和配套前后端。保留 SQLite、图片和已发布制品，勿手工删表或只回滚数据库。若需恢复备份，先核对备份后新增的任务与证据。

如需在隔离环境重现验收，按 P0 后端候选中的[macOS 本机人员检测联调](../../docs/acceptance/vision/macos-mps-yolo.md)准备模拟器、权重和测试素材，选用 `--product` 场景。脚本使用临时库、Redis 和模拟器，运行结束后关闭相关进程，不会给现有站点创建模板或账号。
