# macOS 本机人员检测联调

本页覆盖单机 Apple Silicon、设备模拟器自带的 ZLMediaKit、Ultralytics `yolo26n-pose.pt` 和正式业务任务 Runtime。该流程验证人员状态变化与持久化，不衡量吞吐量或识别精度。

如需在浏览器持续操作，请使用[三仓互动演示](../../../STARTUP.md#apple-芯片-mac-互动演示)。以下脚本在验收结束时退出。

## 准备

- 使用 JDK 17、Maven、FFmpeg、Redis 和带有 PyTorch、Pillow、Ultralytics 的 Python 3.11 环境。Maven 本地缓存需有后端和模拟器依赖。Python 需能在 `mps` 上创建张量。
- 模拟器使用 `device-simulator` 的 `dev` 分支，需包含 `9e769fc` 引入的两张默认验收图。
- 下面的 Maven 预热步骤会直接下载[根 POM](../../../pom.xml)指定的正式 SIP 依赖，无需另行编译 SDK。互动演示的专用缓存与本用例默认的 `~/.m2/repository` 独立。
- 下方命令与[互动演示](../../../STARTUP.md#apple-芯片-mac-互动演示)共用模型准备脚本。先复用本地 `yolo26n-pose.pt`，缺失时从 [Ultralytics v8.4.0](https://github.com/ultralytics/assets/releases/tag/v8.4.0) 下载到 `../yolo/yolo26n-pose.pt`。脚本校验 SHA-256 `eb3bb8268828aeaf515cec23a4bfafd793944a86fe9af94ba7823609c14522a9` 和权重内部版本 `8.3.222`，失败时保留已有文件并停止。`--prepare-model` 只输出校验通过的绝对路径供 `--model` 使用，不启动服务。

## 新 Mac 复现单路人员检测

准备并列的 `voglander/` 和 `device-simulator/` 两份 dev 源码以及上面的工具。使用 macOS 26 或更新版本和原生 arm64 终端。以下命令用 uv 准备 Python，首次需能下载依赖。无需复制旧机器的 Python 虚拟环境、站点库、密钥、视频目录或 SIP 配置。

**一次性准备**　在后端仓库根目录执行。后端验收脚本使用 Maven 离线模式，先用一条指定方法的契约测试准备构建依赖。若 Maven 使用镜像或独立缓存，准备与运行要使用同一个本地仓库。

```bash
(
set -eu
export JAVA_HOME="$(/usr/libexec/java_home -v 17)"
export PATH="$JAVA_HOME/bin:$PATH"
test "$(uname -m)" = arm64
for cmd in mvn redis-server ffmpeg uv; do command -v "$cmd"; done
ffmpeg -hide_banner -encoders 2>/dev/null | grep -w libx264
umask 077
VENV="$HOME/.voglander/vision-mps-check"
test -x "$VENV/bin/python" || uv venv --python 3.11.16 "$VENV"
uv pip install --python "$VENV/bin/python" -r scripts/backend-regression/vision_mac.py
"$VENV/bin/python" -B scripts/backend-regression/vision_mac.py --prepare-model
(cd ../device-simulator && mvn -B -Dmaven.compiler.release=17 -DskipTests package)
mvn -B -pl voglander-web -am -Dmaven.compiler.release=17 \
  -Dtest=VisionPipelineContractTest#administratorPublishesWithUseAndReview \
  -Dsurefire.failIfNoSpecifiedTests=false test
)
```

自动验收使用 `~/.voglander/vision-mps-check` 中的独立 Python 环境，按互动演示脚本锁定的版本安装依赖。worker 从解释器的 `site-packages` 读取 Torch，临时的 `uv run --with` 依赖可能对子进程不可见。使用三仓互动演示时无需另建此环境。

**每次复现**　在后端根目录执行。不要先启动常驻模拟器或后端来给这条命令提供数据。脚本使用自己的临时实例，不接管 `19090`、`19666`、`19818` 或 `6379`。

```bash
(
  set -eu
  export JAVA_HOME="$(/usr/libexec/java_home -v 17)"
  export PATH="$JAVA_HOME/bin:$PATH"
  unset PERSON_JPEG ABSENT_JPEG
  PYTHON="$HOME/.voglander/vision-mps-check/bin/python"
  MODEL=$("$PYTHON" -B scripts/backend-regression/vision_mac.py --prepare-model)
  "$PYTHON" -B scripts/vision-mps-chain/run.py --product \
    --model "$MODEL" \
    --device-script ../device-simulator/scripts/vision-zlm-smoke.sh
)
```

预期终端出现 `PASS`、`VisionPipelineMpsChainTest` 和 `publishOperateAndReview`。该用例通过 HTTP 自动完成发布、授权、预览、检测和复核。它登记临时的 `MPS Camera / MPS stream`，复用模拟器发布的 RTSP 流。在交互站点登录时看不到本轮数据是正常的。

## 已有 Python 环境时单独选择场景

按需选择下列三条命令中的一条。已运行上面的 `--product` 可跳过本节。在后端仓库执行。下面假设两个仓库同级，按实际位置设置解释器和模拟器路径。第一张照片来自 [Ultralytics 示例](https://github.com/ultralytics/ultralytics/blob/main/ultralytics/assets/bus.jpg)，第二张来自 [scikit-image 的 coffee 示例](https://scikit-image.org/docs/stable/api/skimage.data.html#skimage.data.coffee)，作者 Rachel Michetti，CC0。新版模拟器已将这两张验收 JPEG 一起放进 JAR，默认直接使用。旧版仍需提供两张照片。可选的 `PERSON_JPEG`、`ABSENT_JPEG` 会分别覆盖默认图。

```bash
set -eu
PYTHON=/path/to/ultralytics-env/bin/python
MODEL=$("$PYTHON" -B scripts/backend-regression/vision_mac.py --prepare-model)
DEVICE=../device-simulator/scripts/vision-zlm-smoke.sh
unset PERSON_JPEG ABSENT_JPEG
"$PYTHON" -B scripts/vision-mps-chain/run.py --model "$MODEL" --device-script "$DEVICE"
"$PYTHON" -B scripts/vision-mps-chain/run.py --model "$MODEL" --device-script "$DEVICE" --scheduled
"$PYTHON" -B scripts/vision-mps-chain/run.py --model "$MODEL" --device-script "$DEVICE" --product
```

脚本创建私有临时目录，启动专用回环 Redis 和设备进程，使用临时 SQLite、短路径 UDS 和复制的 Python 解释器。私有环境中的 `observe.py` 记录成功推理时的模型、张量和输出信息，仅在故障用例中延迟一次回包。运行结束后关停这些进程，保留 `maven.log`、`surefire.xml`、`chain.db`、`images` 和 `mps.jsonl`。这些材料可能包含现场图片，仅在本机保管。

## 验收判据

`VisionMpsChainTest` 先用设备、通道、权限和已有直播引用建立隔离输入。由 `VisionReleaseService.publish` 发布有序四节点图，`VisionPipelineTaskService.create` 幂等创建任务。测试主动触发生产 `BusinessTaskRuntime.tick()`，由调度器扫描并派发，领取、续租、连续执行和完成事务均走生产代码。停用其他后台定时器以便检查尚未处理的证据请求。

| 采样顺序 | 1 | 2 | 3 | 4 | 5 |
| --- | --- | --- | --- | --- | --- |
| 画面有人 | 是 | 是 | 否 | 否 | 是 |
| 状态版本 | 1 | 1 | 2 | 2 | 3 |
| 累计事件 | 0 | 0 | 1 | 1 | 2 |

- 五帧任务按 25 秒采样，给素材切换和实际截图验证留出时间。逐帧检查 RGB、文件摘要、777 秒自定义 TTL、最新帧、已提交检查点和状态。仅第 3 和第 5 帧产生事件、Outbox 和证据保留请求。
- 持续任务使用默认 5 秒采样、900 秒 TTL、`maxFrames=0`。暂停超过一个采样周期仍持有租约，恢复时保持既有状态，取消后清空领取令牌和租约。共两帧，不产生新事件。
- 前七帧复用同一个进程和模型。检查权重和 predictor 为 `mps`、显存分配大于零和 `PYTORCH_ENABLE_MPS_FALLBACK=0`。伪造输出、损坏帧、过期授权或协议失败不能充当无人样本。
- 第八次推理得到真实结果后，测试环境会将回包延迟 60 秒。此时请求取消，须在 12 秒内释放租约、结束旧进程并移除其 socket，且不写入人员状态、进度或事件。取消事务将未完成的检查点改为 `CANCELLED` 并清除恢复信息，普通截图沿用原有 TTL。已完成的检查点保持原样。第九次推理由新进程在 MPS 上完成，首次基线不产生事件。共记录九次推理，其中八帧提交，事件总数仍为两条。
- 默认没有外部接收方，Outbox 保持 `PENDING`。部署方可提供唯一的 `TrustedVisionEventSink`，按 `transitionKey` 去重后确认。投递超时或失败最多尝试三次，死信可经内部 `retryDeadLetter` 重置。证据保留和普通帧清理独立执行。

### 自动调度复验

第二条命令运行独立的 `VisionScheduledMpsChainTest`。保留 Spring 定时器，测试线程只创建任务、观察结果和操作权限。复核已注册的 `BusinessTaskRuntime.tick` 在任务创建后确实执行，且未抛出异常。两次运行各自建立临时数据库与设备，按顺序执行。

- 前五帧的状态和事件数量与上表一致。测试用本机 `TrustedVisionEventSink` 首次拒收，后台投递器重试。两次变化最终分别尝试 2 次、1 次，均为 `DELIVERED`。第 3、5 帧保留请求成功，资产变为无过期时间的 `EVENT_EVIDENCE`。另三张处理帧仍有 TTL。
- 第 6、7 次推理验证无限任务暂停、恢复和取消。第 8 次完成后暂停新任务再撤销直播权限，任务须进入 `BLOCKED`，保留已完成检查点，拒绝创建新任务。
- 恢复权限后，第 9 次推理建立有人基线。第 10 次使用无人素材，等待真实 MPS 预测已完成、回包仍被延迟的标记后再撤权。租约应释放，旧进程应退出，未完成检查点的恢复引用应清空。状态仍为有人，不追加变化事件。再次授权后，第 11 次由新进程建立无人基线。

若工作进程已经失租，即使恢复扫描尚未更换令牌，也不能推进进度或把任务置为最终失败。恢复扫描依剩余次数及截止时间决定是否重试。此场景由 `VisionExpiredClaimTest` 在真实 SQLite 事务中验证。并发采样干扰进度写入的回归见 `TaskProgressWalContentionTest`。

若上一轮已提交帧和检查点，却在上报进度前中断，新执行在续租成功后补齐落后的进度。已达到帧数上限时直接完成，执行进度和父任务进度与摘要一致。已完成的帧不会再次截图、推理或发布事件。

SQLite 语句绑定参数后仍可能等待写锁。视觉任务在执行更新时用 SQLite 的当前时间和 JVM 时区偏移再次检查租约。若等到锁时租约已过期，旧执行不得获取围栏、延长租期、更新帧或提交终态。有效租约下发生无关写入仍能正常推进。两种情况由 `VisionPipelineLeaseWaitTest` 和 `TaskProgressWalContentionTest` 以独立写连接复验。

### 单通道发布、执行与复核

第三条命令启动仅监听本机的 HTTP 服务。测试在独立库内准备通道和三个临时账号。管理员发布「人员出现检测」并分别授予使用权和复核权。操作员预览后以同一幂等键提交两次，必须只产生一个持续任务。预览不产生任务或变化事件。复核员可查询任务，不能启动预览或停止他人任务。

通过 HTTP 暂停任务并切换模拟素材，再恢复采样。首次有人只建立基线，随后两次变化分别产生无人、有人事件。停止后复核员仍能查看对应的两张原图。管理员无需另行授权即可读取同一事件列表及两张原图。仅有使用权的操作员和撤权后的复核员均无法读取证据。测试还检查禁用缓存、真实 JPEG 解码、MPS 权重和预测器，以及撤销使用权后重放原创建请求会被拒绝。

### 模板草稿与版本升级

在已启用人员检测的站点，用启用的站点管理员打开「人员检测」里的「模板版本」。首次使用先按原流程发布内置模板。重复调用原发布入口只返回官方当前版。

1. **准备样本。** 在后端的运维配置中分别设置 `voglander.vision-runtime.trial.empty-jpeg` 和 `voglander.vision-runtime.trial.person-jpeg`。填写仅后端可读的本地 JPEG 绝对路径，第一张须无人，第二张须有人。缺少样本时草稿仍可保存，试运行不可用。浏览器不上传或指定文件。
2. **选择来源。** 复制会创建独立模板的草稿，原模板后续升级不会改变它。升级会在同一模板下起草下一个版本。草稿可以改名称和检测阈值，使用既有可信插件、模型和四个串行节点。
3. **保存、校验、试运行。** 预期的三次观测依次为无人、有人、无人。首帧建立基线，后两次产生出现和离开。核对样本摘要、观测、事件、图与模型摘要。试运行使用隔离状态，不创建正式任务、图像资产、事件或投递。改动后须重新校验和试运行。
4. **确认发布。** 发布前核对目标版本、阈值和试运行结果。样本或执行内容变化时重新校验并试运行。若别人已经发布了同一模板的新版本，回读当前版并从它重新开始。不要用旧草稿覆盖。草稿的写入代次 `version` 与模板的发布序号 `revision` 分开记录。
5. **按版本授权。** 启用的站点管理员可使用当前版，并可控制和复核各有效版本的任务。其他账号需按通道单独授予新版的使用权、复核权。仅当前版能预览或新建任务。旧任务按原计划继续，原有权限仍可控制任务、复核旧事件和原图。需要撤权时选择对应的历史版本，撤权不会转移到另一版本。

在同一通道保留旧任务再启动新任务，两者会同时采样。若要切换，先确认新版任务运行正常，再按业务需要停止旧任务。发布不会自动替换或停止任何旧任务。

用下列命令单独复验正在运行的任务。试运行从后端的本地文件读取样本，需要显式提供两张图片。模拟器继续通过 ZLM 提供正式任务的画面。

```bash
ABSENT_JPEG=/path/to/coffee.jpg PERSON_JPEG=/path/to/bus.jpg \
  "$PYTHON" -B scripts/vision-mps-chain/run.py --model "$MODEL" --device-script "$DEVICE" --versions
```

测试先在第一版上产生一条带原图的事件。保持采样，完成第二版的保存、校验、试运行和发布。重试发布须返回同一结果，新版初始授权为空。旧任务的帧序号须继续递增，发布前后的事件、原图字节和绑定版本须一致。切换素材后，原任务仍须产生第二条事件并能复核。

## 正式运行配置

联调脚本会注入下列配置。自行运行时在可信启动配置中提供文件和摘要，任务和 Python 作业不得指定路径。使用属主可访问的私有目录（0700）和新 socket 路径。解释器、脚本、清单和权重使用真实文件，避免符号链接。

```yaml
voglander:
  task:
    enabled: true
    runtime-enabled: true
  vision-runtime:
    enabled: true
    python:
      enabled: true
      transport: uds
      socket: /private/tmp/vision-private/worker.sock
      python-executable: /path/to/venv/bin/python
      worker-script: /path/to/plugins/vision-runtime/realtime_worker.py
      manifest-path: /path/to/plugin.json
      profile: py311-mps-yolo-pose
      accelerator: mps
      model-path: /path/to/yolo26n-pose.pt
      plugin-id: lunasaw.yolo-person
      plugin-instance-id: yolo-person-default
      plugin-version: 1.0.0
      model-asset-id: yolo26n-pose
      bundle-sha256: <worker 脚本原始字节的 SHA-256>
      model-asset-sha256: <权重原始字节的 SHA-256>
      manifest-sha256: <清单原始字节的 SHA-256>
      job-timeout: 50s
      max-restarts-per-minute: 6
```

单机实时清单为仅含以下五项的 JSON 对象。摘要均使用小写十六进制。离线插件包自检仍通过原有 `offline_runner.py` 单独执行。

```json
{
  "id": "lunasaw.yolo-person",
  "version": "1.0.0",
  "profile": "py311-mps-yolo-pose",
  "bundleSha256": "<worker 脚本摘要>",
  "modelAssetSha256": "<权重摘要>"
}
```

首次启动不占用重启预算。相同插件实例的后续启动按滚动 60 秒计数，失败的启动尝试也计入。就绪进程复用不扣额度。达到限制后当前帧失败，后续帧可在额度恢复后重试。预算驻留于当前 JVM，应用重启会重置。

本机 worker 同时只执行一次模型推理。等待使用模型或等待 UDS 应答时，任务线程每约 200 毫秒检查取消请求，按当前任务租约的刷新周期续租。排队任务退出不影响正在推理的任务。已发送的推理被取消或超时时，执行器会在交给下一个任务前关闭原进程。后续启动仍计入同一个重启预算。暂停允许在途帧完成。

暂停期间和推理等待期间仍需续租。视觉任务每次续租都会从数据库核对任务所有者、账号状态、角色授权和绑定的在线设备与通道。必须保留 `Device:Device:Query`、`Device:Cmd:Live` 和 `Image:Collection:Create` 三项权限。检查点和状态提交事务再次核验授权，防止两次心跳之间撤权后仍接收迟到结果。

若在暂停或推理期间撤权，流水线健康状态变为 `BLOCKED`，业务执行以 `VISION_TASK_BLOCKED` 受控失败。不把在途截图计入已完成帧，不新增状态、事件、Outbox 或证据请求。已完成的检查点保留，未完成的检查点标为 `FAILED` 并清除恢复字段，普通截图沿用原 TTL。恢复权限后需重新通过创建校验。撤权、租约过期、用户取消分别由 `VisionPipelineRuntimeTest` 和 `VisionPipelineTaskHandlerTest` 覆盖。

除真机链路外，推理阻塞时的回收、重启限额和迟到结果分别由 `VisionWorkerCancellationTest`、`LocalPythonRuntimeSupervisorTest` 和 `VisionPythonPluginExecutorTest` 验证。
