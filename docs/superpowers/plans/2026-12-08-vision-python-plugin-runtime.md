# Voglander：Python 视觉插件运行时实施方案

> 文档提案；不改变现有代码、部署或任务契约。所有新接口与门禁均待实现。

**建议：ZIP 用于交付，固定版本镜像用于运行。** 平台负责设备授权、租流、调度、任务状态、事件入库和地图；插件只读取分配给它的流、执行推理、按统一协议上报。任务以插件声明的检测类型为准，不再从前端硬编码类型。以下是实施方案，不是已上线能力。

## 1. 现在实现到哪

前端「视觉任务」使用 `/synthetic-vision/tasks`，后端 `/api/v1/synthetic-vision/tasks` 受启用开关与站点管理员限制；当前模型执行与事件链路存在，但入口仍围绕固定模板、固定 Python sidecar 和经过配置的输入。插件管理不是注册市场：没有 Python ZIP 动态安装、独立版本发布、声明式检测类型或通用 GPU 调度。现有授权 ONVIF 单帧 PERSON 支持与通用插件能力分开，不能用它作为验收替代。优先复用现有任务基础、媒体租约、事件持久化、证据、权限和行政区目录，不把合成来源复制到正式服务。 核对基线：[后端 c09d5ce7](https://github.com/lunasaw/voglander/tree/c09d5ce7b4d9592d9830fb132fe6928fa50070fe)、[前端 ec2bd2d7](https://github.com/lunasaw/voglander-vben-frontend/tree/ec2bd2d7fa19e9696e52420225e5cbbc1119e5c1)。现有 [Python sidecar](https://github.com/lunasaw/voglander/tree/c09d5ce7b4d9592d9830fb132fe6928fa50070fe/plugins/synthetic-vision) 固定 CPU；管理页主要读取 `/api/v1/synthetic-vision/status`、更新 `/setting`，而不是安装包。`VisionTaskHandler` 调用固定 worker，`VisionEventStore` 在任务完成事务内写入批次/观测；内部证据上传并非事件上报。天眼拥有自己的区域和事件接口，两者还没有统一通路。

## 2. 插件包、安装和运行环境

管理员可「导入插件 ZIP」或「从模板创建」：后者生成标准目录、示例脚本和测试文件，之后走同一套导入校验。不要直接把在页面输入的任意代码交给主服务执行。包内包含 `plugin.yaml`、Python 代码、锁定的依赖与哈希、对应平台 wheelhouse、模型与校验值、参数 JSON Schema、合成样本与自检期望。资源过大可引用已审批、固定 SHA 的内部模型制品；若选择完全离线，必须在包或经审批的本地制品中齐备。请求到达时不临时 `pip install`、不下载权重。ZIP 不包括宿主机 GPU 驱动。

```yaml
apiVersion: vision.v1
id: com.example.vehicle-count
version: 1.0.0
entrypoint: app.main
detectors:
  - id: vehicle.count
    label: 车辆计数
    paramsSchema: schemas/vehicle-count.json
runtimes:
  - id: cpu
    profile: py311-cpu
    wheels: wheelhouse/cpu
  - id: gpu
    profile: py311-cuda
    wheels: wheelhouse/gpu
    minVramMiB: 4096
assets:
  - path: models/model.onnx
    sha256: <发布时的模型哈希>
```

生命周期：上传 → 校验包和协议 → 对应环境自检 → 发布 → 停用或回滚。校验解压大小、文件数量、内容哈希和目录边界，禁止链接、跨目录写入和未知包入口。平台维护获准的基础镜像及 Python/CUDA 组合，由隔离构建器产生带摘要的镜像；检查依赖与模型来源，禁止镜像任意访问外网。已运行任务固定记录插件版本和镜像摘要，更新不静默换模型。GPU 节点要求宿主机有兼容驱动和容器运行时，Worker 只看到分配给它的 GPU；不支持 CPU 的插件不得暗降 CPU。参考 [OCI 镜像描述符](https://github.com/opencontainers/image-spec/blob/v1.1.1/descriptor.md) 和 [NVIDIA 容器工具](https://docs.nvidia.com/datacenter/cloud-native/container-toolkit/install-guide.html)。

## 3. 启动契约与执行边界

每个任务按机位生成可独立观察、恢复和停止的执行记录。Voglander 解析授权 `deviceId/channelId`，向媒体服务租用流，把短时地址交给对应 Worker。插件不接受用户随意填写的 RTSP 地址，不拿平台管理员凭据。Worker 以非特权身份、只读包、独立临时盘运行；限 CPU、内存、GPU、并发、运行时间和输出，默认只连接获准媒体与本地上报代理。宿主机路径、Docker socket、数据库和 Redis 不向插件开放。第三方包审查失败不发布；隔离不等价于信任任意外部代码。

入口统一为 `python -m app.main --spec /run/vision/job.json`。参数文件权限随执行隔离，敏感流地址通过同会话媒体租约解析，不放命令行、日志或事件。启动前以受审的 `paramsSchema` 校验配置。约定 `ready`（可拉流）、心跳、退出码、停机信号和超时；worker 丢失由服务端按租约状态重试，退避不阻塞其他机位。GPU 不足显示「等待 GPU」，设备未上线显示「等待设备」，不冒充运行。 首版输入约定：插件凭 Worker 注入的本地会话，通过上报代理的 `GET /v1/source` 读取 `{protocol, url, expiresAt}`；URL 指向平台允许的内网 RTSP 租约。地址临期或流断时重新解析同一 `leaseRef`，不能提交新目标。关任务先撤销租约与上报令牌，阻止后续接收新事件；已入库事件保留。

```json
{
  "apiVersion": "vision.v1",
  "taskId": "vt_123",
  "executionId": "vx_456",
  "detector": "vehicle.count",
  "source": { "deviceId": "cam-01", "channelId": "main", "leaseRef": "lease_789" },
  "runtime": { "profile": "py311-cuda", "accelerator": "cuda" },
  "params": { "sampleFps": 2, "confidenceMin": 0.65 },
  "localEvents": "http://127.0.0.1:7761/v1/events"
}
```

## 4. 所有插件共用一份事件协议

插件与本地代理使用同一个 JSON Schema；结构参考 [CloudEvents 1.0](https://github.com/cloudevents/spec/blob/v1.0.2/cloudevents/spec.md)，字段验证采用 [JSON Schema 2020-12](https://json-schema.org/draft/2020-12)。Voglander 的任务／机位身份、插件版本、区域和归属由代理从执行上下文补齐并在平台二次校验，不信任插件自报。推理结果仅包含事件 ID、检测类型、UTC 观察时间、置信度、结构化结果和可选证据引用；生命周期和错误日志走独立通道。

```json
{
  "specversion": "1.0",
  "id": "obs_01J001",
  "type": "voglander.vision.detected.v1",
  "source": "urn:voglander:execution:vx_456",
  "time": "2026-12-08T14:00:00.120Z",
  "data": {
    "detectionType": "vehicle.count",
    "confidence": 0.93,
    "objects": [{ "class": "vehicle", "bbox": [0.12, 0.33, 0.28, 0.40] }],
    "evidenceRef": "upload_001"
  }
}
```

`bbox` 按 `[x,y,宽,高]` 用 [0,1] 归一化，左上原点，无框能力可不填；具体检测结果按类型声明子 Schema。代理按执行令牌验证授权，事件 ID 在同执行内稳定；平台以 `(组织, executionId, eventId)` 去重，证据只接受关联执行预先获得的一次性上传引用，禁止插件传任意 URL 或跨任务文件。平台持久化或确认同一事件后才返回成功；重复请求返回相同结果，`422` 不再重试，`429/5xx` 有界退避并显式记积压/失败。写入 SQL 与发布 outbox 同事务；SSE 用持久游标恢复，允许至少一次投递并在页面去重，不声称网络端到端恰好一次。

## 5. 创建视觉任务与右侧实时地图

抽屉参考仓库项目 skill：左对齐标题和说明、纵向分组、主要按钮固定底部。先选已发布的「检测类型」，显示插件、版本及 CPU/GPU，随后选择【行政区域】或【指定设备／通道】，最后设置该类型自己的参数。区域选择不受当前库存限制；没机位可保存为「等待设备」，后续按明确区划归属、权限、在线状态自动纳入，停用或离线就收回租约。区划树判断含下级，不用编码前缀猜。两条也支持：区域作为设备筛选后锁定手选机位，或保存动态地域范围，由 UI 区分。

任务页左侧为配置、运行状态和设备列表，右侧为地图。页面订阅任务授权范围内的真实命中事件，显示时间、机位、检测类型和授权缩略图，点事件定位并打开证据；暂停自动跟随不会停止订阅。未配置高德或无可信坐标时保留事件列表，明确不绘图。以机位上报时的已知位置匹配事件；不把推理画面目标框当地图坐标。断线重连按游标补发、历史不污染实时，唯一事件不重复冒泡。 建议的新接口（非现有接口）：`GET /api/v1/vision/detectors` 返回已发布类型及参数 Schema；`POST /api/v1/vision/tasks` 同时固化插件版本和授权范围；`GET /api/v1/vision/tasks/{id}/events` 查询历史，`GET /api/v1/vision/tasks/{id}/events/stream` 按 `Last-Event-ID` 续读。权限检查在服务端做，列表、SSE 和证据下载使用同一任务访问范围。

## 6. 前后端拆分与验收

- [ ] **协议与兼容。** 固定 manifest、运行 spec、事件 JSON Schema/ref runner；一套现有检测能力用官方适配器走同协议；历史任务版本和事件不重写；CPU/GPU 各有离线自检样例。

- [ ] **插件管理。** 新增版本化注册、校验、发布、检测类型与参数查询。失效或撤回的版本不可新建；既有任务是否停机由明确的停用操作决定。验证坏包拒绝、GPU 不可用、模型版本更新/回滚和密钥不泄露。

- [ ] **任务与 Worker。** 按类型和授权范围展开、按资源调度、获取媒体租约和持久执行；验证 0 台创建后设备上线、掉线/重连、停止、抢占或重启不会越权或重复采集。兼容现有单通道入口。

- [ ] **事件与地图。** 两个不同测试插件使用同一个上报 API，端到端校验真实合成视频→模型命中→事件落库→浏览器地图→受权截图。附失败、重复事件、乱序、断线续读、未知坐标和跨账号隔离验收。

- [ ] **发布报告。** 云电脑验后端和 CPU；GPU 验兼容节点；Mac 隔离预览验创建抽屉、事件推送与地图。现有 18080 不先替换。分别报告 首帧→可推理、帧→事件持久化、事件→UI 等分段 P95/P99，以及 CPU/GPU/显存、异常率及租约回收；先用真实基线决定目标，不将示例数据当容量结论。

## 7. 离线 Conda 实施细则（上述示例的发布约束）

**决策：由平台可信 runner 从空 prefix 构建，每个目标组合独立发布。** 不复用或修改宿主机 base、不执行 ZIP 提供的脚本安装器/Dockerfile/CI pipeline、不以运行时临时安装代替发布。统一镜像摘要比把 Conda 直接装在宿主更易冻结与回滚，且便于限制资源；直接运行 ZIP 不可接受。早期优先 Ubuntu x86_64 CPU + Ubuntu x86_64 NVIDIA CUDA，同一 ZIP 可以携带多个 profile，但不默认跨平台可跑。

```text
plugin.zip
├── plugin.yaml
├── app/main.py
├── schemas/vehicle-count.json
├── models/model.onnx
├── samples/{positive.mp4,negative.mp4,expected.json}
├── checksums.sha256
└── runtimes/
    ├── linux-64-cpu/
    │   ├── environment.yml
    │   ├── conda-lock.yml
    │   ├── explicit-local.txt
    │   ├── conda-pkgs/
    │   ├── pip.lock
    │   └── wheelhouse/
    └── linux-64-cuda/
        └── 同样七项（各自锁、制品及 SHA；并非共用 CPU 产物）
```

每个 `runtimes[]` 声明 `id`、`condaSubdir`、OCI `platform`、`accelerator`、平台白名单的 `baseProfile`、`environment`、`condaLock`、`pipLock`、`artifactIndex`，以及 GPU 所需 CUDA/驱动兼容策略、最低显存和硬件限制。每条 profile 都必须有自己的 `environment.yml`，或者由 manifest 显式指向该 profile 的 `conda.yaml`；这是可审查的依赖意图，不是可复现的锁。若无 pip 依赖，提交空锁和空清单；否则只允许匹配 Python ABI/平台的预构建 wheel 和 SHA256。模型、样本、自检入口与预期结果亦必须列在工件清单。大文件可用已授权本地制品 `artifactRef + sha256`，只允许平台预挂载离线工件，不允许插件指定网络下载源。压缩包摘要由平台在上传时计算，不写入包本身；清单以外的可执行内容拒绝。上面简化 manifest 示例不包含本节的必填 profile 字段，不能直接发布。

1. **校验。** 私有暂存对象存储；限制压缩/展开总量、条目数及单件大小；拒绝目录穿越、重复或大小写折叠冲突文件名、符号/硬链接和特殊文件，校验所有 SHA 与制品授权、许可证、包/模型来源；校验 manifest、启动入口和参数 Schema。插件代码及自检入口须先审；Conda 制品安装也可能执行其自带脚本：仅允许预审准入的包，拒绝未审高风险钩子及激活脚本，整个安装过程非特权且断网。禁止 ZIP 自定义安装钩子、源码包构建、可编辑安装、任意 index/channel URL 和 Conda 清单内隐式联网 pip 子步骤。
2. **初始化。** 可信 runner 用获准 OCI 基础镜像的精确摘要和受平台控制的 Conda 版本，禁外网、无预置环境/包缓存的隔离容器；仅从摘要校验后的本地 `.conda`/`.tar.bz2` 生成等价本地 explicit spec（平台负责写入 bundle 解析后的绝对 file URI），在清空默认包配置后 `conda create --offline --no-default-packages --prefix /opt/vision/env --file <runner-generated-explicit>`。其后由 prefix 解释器执行 `-m pip install --no-index --find-links <verified-wheelhouse> --only-binary=:all: --require-hashes --no-deps -r <verified-pip.lock>`（全量列传递依赖并校验 `pip check`）。不重求解，不回退索引；缺包/哈希错误直接失败。不从 shell 激活脚本取环境；runner 仅注入审查过的运行参数。
3. **自检与产物。** 平台 runner 初始化环境；插件唯一可运行的验证代码是审核过的自检入口，在独立非特权、无网、无摄像头凭据的沙箱运行，只读模型/正负合成样本。对每个声明 profile 校验设备实际执行（GPU 通过物理设备识别及运行器遥测证实，禁止 CPU 冒充或静默回退），跑真实推理，验证统一事件/证据预期。GPU 节点驱动和容器工具链由宿主管理，不来自 ZIP。生成镜像摘要、依赖清单/SBOM、签名、构建证据和每 profile 的自检报告；二次纯离线冷构建核对包/模型/环境清单、事件，不预设镜像层时间戳可做到字节级复现。
4. **兼容矩阵。** Ubuntu ARM64 需要独立 `linux-aarch64` 锁与 native 运行验收；Mac 用于浏览器产品验收时不等于支持 macOS 插件执行。macOS 原生要另建 `osx-arm64` / `osx-64` profile 并验签隔离；Linux 容器里的 CPU 体验不验证 MPS 或 CUDA。发布 UI 只显示已在对应 runner 真实验证的 profile。后续可试 `conda-pack` 以加快同目标部署：产物仍由平台从已验 prefix 构建、锁摘要/前缀重定位和解包自检，不能跨 OS/CPU 架构，不能取代原始锁、包来源和回归测试。

参考：[Conda 环境管理与显式锁](https://docs.conda.io/projects/conda/en/stable/user-guide/tasks/manage-environments.html)、[Conda CLI 离线选项](https://docs.conda.io/projects/conda/en/stable/commands/create.html)、[conda-lock](https://conda.github.io/conda-lock/)、[conda-pack](https://conda.github.io/conda-pack/)。

## 8. 资源、发布门禁与实施顺序

- **协议不混用。** Manifest 用 `apiVersion: vision.v1`；Job Spec v1 独立校验、拒绝不支持的版本并记录执行尝试 fence；CloudEvents envelope `specversion: "1.0"` 与事件类型版本 `voglander.vision.detected.v1` 分开管理。新增可选字段和次版本适配可兼容，破坏性变更须新契约版本且双读或明确迁移，不重写历史发布物或事件。
- **资源与权限。** 管理 API：`POST /api/v1/vision/plugin-imports`（提交临时上传引用，返回 ID）；`GET /api/v1/vision/plugin-imports/{id}`（验证状态与脱敏报告）；`GET /api/v1/vision/plugins/{id}/versions`；`POST /api/v1/vision/plugins/{id}/versions/{version}:publish`、`:revoke`；优先用现有任务基础跑 import/build/test 状态。操作者必须有对应管理权限，导入和发布均写审计，默认拒绝跨站点引用；任务创建权限单独授权。上传/创建按租户和幂等键+请求摘要，键相同内容相同返原 ID，不同返 409；版本与包摘要绑定且不可覆盖。执行时服务端按租户、任务、尝试 fence、设备、到期和撤销检查 lease/事件授权。
- **数据与故障。** SQL 存插件版本、运行矩阵、激活指针/版本 CAS、任务配置及执行、事件去重键和 outbox；对象存储放不可变工件和受控证据。Redis 可作加速不作事件真值。同执行同事件 ID 同摘要返回已有结果，异内容 409，过期 fence 不能首次写入。持续任务掉线标记并退避、恢复重新授权，无不受限的历史补跑。停用后新订阅/执行拒绝，按明确策略撤销已运行版本；停止任务递增 fence、销毁媒体与上报凭据并确认资源回收。
- **发布与回滚。** 状态 `UPLOADED → VERIFIED → BUILT → SELF_TESTED → APPROVED → PUBLISHED`，失败状态和原因可见，不能跳过目标 profile 的自检；先站点白名单+合成来源 canary，再运营方显式扩大。新任务固化版本/镜像摘要；切回前一获准摘要只影响新任务，存量重启切版明确审批并记录；危险版本立即撤销并干净停止，无健康版本就隔离，不静默切代码/模型。旧 `/synthetic-vision` 和其历史不破坏，先不开生产开关。
- **实施切片。** A 冻结 schemas、虚拟 runner 与数据库迁移/回滚文档；B 离线 CPU 导入至可审发布，维护官方示例；C 独立 CUDA profile 的真实推理和限额；D 统一事件与任务机位租约打通，前端消费而不硬编码 detector；E 区域动态成员和右侧地图上线（已验证的显式绑定/权限/版本；坐标只来自平台），渐进开通。每阶段独立验收，不用 GPU 交付阻塞最先验证的 CPU 路径，不宣布未验平台。

| 可复跑门禁（实施后） | 应保存的证据与断言 |
| --- | --- |
| 空环境 + 断网分别构建 CPU、CUDA | 固定 runner/base digest、冷缓存、构建日志、包哈希/SBOM、正负样本与规范事件；CUDA 附实际设备利用/硬件与运行时；同预期允许预先声明的数值容差 |
| 坏 ZIP / 依赖 / 设备 | 越目录、重复项、压缩膨胀、错哈希、缺本地包、错 ABI、无驱动/GPU 不足逐项拒绝或明确等待；没有宿主写入、联网补包、CPU 静默回退或产出假成功 |
| 固定输入及租约安全 | 两种插件通过同一契约；真实合成视频→推理→SQL→SSE→浏览器证据；过期租约、跨账号、任意 URL、伪造机位/区划/身份与未知事件类型均拒绝，无日志泄密 |
| 事件重试与撤销 | 重放、不同摘要冲突、worker 失联、重启补偿、SSE 续读、迟到事件、撤销与回滚；验证 durable DB 与 outbox，无重复呈现，无孤儿任务/媒体租约 |
| 区域、地图、兼容 | 零设备可建、授权下级绑定上线加入、越区/未绑定不加入、锁定手选不扩展、无可信坐标不绘制；旧单通道仍可用。通用视觉事件不支持身份识别/重识别或插件生成地理位置。 |

复跑记录最少包含提交 SHA、profile/包/模型/镜像摘要、浏览器/OS、GPU 驱动及资源、输入 fixture 哈希、测试退出码、失败证据、事件 ID 与租约回收状态；记录应用和浏览器是否实际打开，SLO 通过实测再阈值化。本文为方案，不声称已执行实现或通过验收。
