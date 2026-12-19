# ONVIF 异机复跑与验收

日常按[接口契约测试](../../../../docs/development/workflow.md#后端独立验收)使用 Mock 数据，模拟 ONVIF 设备能力、SOAP 应答、ZLM 回调和异常，核对授权、响应、会话和回收。**仅用户明确要求真实验收时才执行指定的环境步骤，全量另需明确要求。**

若指定实测需要设备和码流，按[公共环境](e2e.md#按场景选用)选择模拟设备和常驻主辅流。记录后端候选 SHA、Java 17、ZLMediaKit 镜像摘要和 Onvif-Proxy Client/Server 版本。用隔离库、合成素材和专用凭据，不接入现场设备。只验后端时跳过页面和截图。

## 前端或联调专项复跑

仅在用户另行要求前端或联调并覆盖所选脚本范围时，锁定匹配的前端 Git SHA、项目指定的 Node/pnpm 和支持 H.264 的 Chromium。

1. 首选从目标后端提交运行 `.github/workflows/onvif-release-e2e.yml`，按该提交的 `VOG_FRONTEND_SHA` 构建配对前端。前端变更需同时更新该固定 SHA。运行产物名 `onvif-paired-release-evidence`；记录 run、两端 SHA、媒体固定制品、SDK 坐标及浏览器版本。不要用 PR 合并预览的 SHA 冒充被点验的分支。
2. 异机以该工作流的装配顺序为准：前端用 `pnpm install --frozen-lockfile` 和 `pnpm --filter @vben/web-antd build`；Linux Docker Compose 使用 `scripts/lab-e2e/compose.yml:scripts/onvif-lab/release-compose.yml` 与工作流的一次性凭据／归档覆盖文件。配置相同 TZ 和共同录像目录、独立临时 DB、回环通信及凭据规则测试摄像头。确认 Noto Sans CJK（`fc-match -f '%{family}\n' 'sans-serif:lang=zh-cn'`），然后用工作流给出的 `CHROME`、`VOG_PLAYWRIGHT`、`VOG_FRONTEND_DIST`、`VOG_EVIDENCE` 调用 `node scripts/onvif-lab/release-smoke.mjs`。不得指向生产栈。
3. 人形场景另按工作流执行 `scripts/onvif-lab/person-browser-fixture.sh`，取受校验的 YOLO11n 权重及合成角色图，准备主路有角色/辅路纯色。该脚本面向 CI（需要 `RUNNER_TEMP`、`GITHUB_ENV` 和上一阶段的 Compose 覆盖配置）。独立 API 快速验收可在同样的本地隔离栈设置专用 `VOG_ONVIF_LAB_TOKEN` 后运行 `node scripts/onvif-lab/person-smoke.mjs`；它拒绝远端地址和已在运行的模拟器。且 API 通过不代表浏览器通过。

## 不可合并的验收范围

以下为不同真实验收目标，按用户明确指定的项目独立取证，不因命中一项追加其余项。

| 范围 | 必须观察 |
|---|---|
| 导航和权限 | 默认 admin 登录，后端真实菜单树里的“设备管理 → ONVIF 设备”无重复且浏览器点击成功；旧 `/media/onvif` 链接和操作权限仍可用；Lab 还在“协议验证 → ONVIF Lab”。验证旧库与只拥有 ONVIF 权限的角色没被新增其他设备操作权。 |
| 正式详情 / Lab | 正式详情从纳管的设备进入；Lab 仅操作者自己的独立 Server，不新建正式设备或任务。FLV/WebRTC 用实际解码帧与尺寸判定，停止后检查租约。Lab 控制和正式详情的截图分别记录。 |
| PTZ 和事件 | PTZ 用设备位置读回证明移动/停止，验证预置位保存、调用、删除；PullPoint 验真实通知、续订、退订。只返回 SOAP 200、API 200 或事件订阅 ID 不算完整通过。 |
| 云端录像 | 用真实媒体源及 ZLM 写新 MP4，停止后查询新片段，确认浏览器解码、Range 与签名权限。Lab 和正式云录归档隔离，不把一个页面的结果算到另一个。停录成功但查询空，先核对 ZLM 与后端 TZ/卷路径及封片延迟。 |
| 设备原生录像 | 独立确认设备录制任务、UTC 时间窗、回放 URI 和解码；必须用 Maven Central 正式 SDK 重跑详情/Lab 才能记为正式产品通过。源码候选或独立 SDK 通过不替代平台。只打开匹配片段不等于支持帧级 seek、倍速或完整 Profile G。 |
| 人形检测 | 真实 ONVIF→ZLM 抓拍→模型，合成正例命中、空场景不报。正式详情检查任务入库与原图显示；Lab 只测临时检测，无正式任务和持久证据，不识别人脸身份。 |
| 真机 / 压测 | 多厂商、组播、生产 TURN、长时间负载单列；不能由回环合成视频推断。 |

产物按场景保存：`result.json`、`person-result.json`、对应 smoke 日志、中文正常的截图。明确“模拟器／正式浏览器／真机”层级，写清“失败／阻塞／未覆盖／不适用”。通过需要用户入口的真实行为，不能用数据桩、旧报告或仅构建成功代替。原始日志或截图发布前去掉设备口令、凭证和可重放 URL。

## 设备原生录像复测（ONVIF SDK 0.1.2）

仅在用户指定设备原生录像真实验收时使用。浏览器步骤另需明确要求页面或联调。

- 使用 Maven Central 的 `io.github.lunasaw:onvif-client:0.1.2`、`onvif-server:0.1.2`；先核对下载和校验和。设备录像与云端录像分别验收。
- 按 paired workflow 创建独立临时归档根目录：Voglander 可写；回环 ZLM 不挂载设备侧文件，由隔离的 FFmpeg 只发布已完成的合成归档。不要指向生产或共享录像目录。配好 `voglander.onvif.lab-device-archive-directory`，默认不启动合成录像；在 ONVIF Lab 拥有运行中的 Server 后点击「检查设备能力」才启动独立录像模拟进程。配置仅用于与 ZLM 共用网络的隔离实验室。
- 打开 `ONVIF_E2E_NATIVE_ARCHIVE=true`，分别从已纳管设备详情和 ONVIF Lab 起停预置录像任务。确认未封片不能查询、UTC 重叠命中而相接不命中、浏览器真解码 320×180 HTTP-FLV、停止成功、匿名停止拒绝，Lab 不增加正式设备记录。工作流内正式详情使用独立回环模拟器，不借用 Lab 的录像流。
- 录像浏览器证据为 `onvif-device-recording.png` 和 `onvif-lab-device-recording.png`。真机 RTSP 时钟定位、回放倍速、完整 Profile G、厂商兼容不由此证明。

浏览器回归优先在 runner 用预装 Java 17 和 Maven 构建，再用 `scripts/onvif-lab/runtime.Dockerfile` 启动刚构建的 JAR；运行镜像不重复向 Central 拉取构建依赖。Central 429 发生在环境准备时，不能记为产品失败或通过。
