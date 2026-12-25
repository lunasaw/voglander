---
name: voglander-workflow
description: Use when a user starts or resumes a Voglander feature, fix or cross-repository delivery, including “推进需求”“定契约”“写方案”“继续开发”“验收交接” and “从 Issue 到交付”.
---

# Voglander 研发流程

从用户指定的目标和已有证据出发，推进到授权范围内的下一项可验证结果。只问会改变范围、契约或交付决定的问题。保留已确认的决定和已有改动。

## 找到入口

从当前工作区定位受影响的仓库。逐仓读当前候选的 `AGENTS.md`，先用 `contract-collaboration`，再用下表的专业 Skill。未自动发现时直接读该仓 `.agents/skills/<名称>/SKILL.md`。同一份规范读一次，避免递归调用本入口。

| 影响范围 | 仓库 | 专业 Skill |
|---|---|---|
| 平台业务、HTTP、事件 | `voglander` | `voglander-development`，按需用 `voglander-api-contract` 和 `voglander-governance` |
| 页面、组件 | `voglander-vben-frontend` | `voglander-frontend` |
| 设备行为与控制 | `device-simulator` | `device-simulator` |
| SIP、GB28181 | `Sip-Proxy` | `sip-proxy` |
| ONVIF | `Onvif-Proxy` | `onvif-proxy` |
| ZLM 媒体封装 | `zlm-spring-boot-starter` | `zlm-spring-boot-starter` |

查任务记录、分支、完整提交 SHA、工作树差异和实际调用方向。标明谁提供、谁消费、哪些仓只需交接。缺少对端仓库时先做本仓可独立验证的工作，列出缺失证据。只读、仅方案、仅验收等请求在指定范围内结束。

## 新环境预检与补齐

首次进入全新云端或本机环境推进任务前，先做一次轻量自检；已具备的工具与 Skill 直接跳过，不重复安装。所有补装动作使用非交互参数，外部 Skill 一律注册到用户级目录，**禁止污染仓库工作树**。

1. **本仓运行时与基线。** 读受影响仓库专业 Skill 的「新环境依赖与基线」小节，补齐缺失的运行时或校验包。默认执行离线/Mock 基线验证，不启动外部服务、真实设备或联调环境。
2. **Apifox CLI 与官方 Skill。** 本轮涉及 HTTP 接口或 JSON Mock 评审、分支同步、导出或回归时，检查 `apifox --version`（缺失则 `npm install -g apifox-cli@2.2.12`），并在临时目录运行 `npx -y skills add https://apifox.com --all -y` 将官方 `apifox-*` 系列 Skill 注册到用户级目录。
3. **通用流程与设计 Skill。** 若当前 Agent 尚未加载 `superpowers` 流程 Skill（`obra/superpowers` 的 `brainstorming`、`writing-plans`、`executing-plans`、`test-driven-development`、`verification-before-completion`、`requesting-code-review`、`receiving-code-review`、`systematic-debugging`），可从上游拉取并注册到用户级目录；涉及新页面交互实现时另按对应仓 PRD/规范核对是否需要 `apple-design`（有锁定提交时按指定 SHA 拉取）。缺少外部 Skill 时仍按本流程和仓库规范执行，并标明未调用项。
4. **Apifox 鉴权门禁与防泄漏。** 在线读写或导出 Apifox 前，检查环境变量 `APIFOX_CLI_ACCESS_TOKEN` 或 `apifox auth status`。未鉴权时暂停并请求用户通过安全凭据方式提供令牌，禁止硬编码进脚本或仓库，禁止在日志与回复中打印令牌。使用 `apifox auth login` 时确保 `~/.apifox/config.toml` 权限为 `0600`；执行 `apifox` 命令时在仓库外目录运行或及时清理仓内自动生成的 `.apifox/` 目录。仅做离线编码或复跑仓内冻结快照时，不阻塞于 Apifox 鉴权。

## 推进与续接

新需求按以下顺序执行。收到“继续”时对照上次交接和当前候选，从首个未满足的条件接续。状态有变化只重查受影响的部分。下列通用 Skill 按阶段使用，缺少工具时沿用仓库规范，标明未执行的步骤。

1. **定需求。** 用 `superpowers:brainstorming` 查同类实现和现有约定。新功能先输出 **Check 关键点**，列目标、非目标、验收场景、已核实的代码位置、影响仓、兼容风险和需拍板的选项。等用户确认后再设计。小 Bug 先复现原失败并确定直接依赖。
2. **定契约。** 按下表确定每个边界的输入。既有对外行为必须变化时，先列旧值、新值、调用方、迁移与回退，单独取得明确决定。
3. **写方案。** 逐仓写清模块、数据、调用链、异常处理、测试断言和回退，按本仓规范自审。用 `superpowers:writing-plans` 把已确认的设计拆成可逐项验证的任务，标出依赖与可并行项。只要方案时，标明尚未冻结的假设。
4. **开发。** 契约条件满足后，各仓按 `superpowers:executing-plans` 和 `superpowers:test-driven-development` 独立实施。先验证测试因预期原因失败，再最小实现、复验、重构。前端离线回放，后端用 MockMvc 等调用真实候选逻辑，只替代外部依赖。无需启动对端。
5. **验收与评审。** 先开发自验，再由独立 QA 在干净的同一完整 SHA、同版输入和相同范围复验。按仓库选测。用 `superpowers:verification-before-completion` 核实实跑、失败、跳过和未测项。按需用 `superpowers:requesting-code-review` 审查差异。分开记录自验、QA、评审和 CI。契约与约定门禁全部通过即达到交付与上线标准，不私自追加重型 E2E 或部署项。
6. **交付。** 用公共协作模板逐仓交接，列关联 PR、必需检查、依赖顺序、风险和回退版本。合并前核对目标分支与自动发布影响。远端写入、合入、真实联调、发包和部署分别核对授权。只执行已授权的动作。

## 契约判断

| 可核实的情况 | 进入实现前需要什么 |
|---|---|
| 只改交互、内部重构或修复偏差，现有契约和样例足够 | 记录复用的版本和场景，直接选关联用例，跳过契约 PR。 |
| 平台 HTTP 或 JSON Mock 新增、变化或缺场景 | 用 `apifox-cli` 和 `apifox-workflow-api-lifecycle` 评审定义、权限、成功、空值、拒绝、异常及适用的回读、异步终态。按两仓 Apifox 文档从同一次核准导出生成脱敏快照和锁。分仓提契约 PR，核对场景、版本、SHA-256 与跨仓检查。两仓 `dev` 都合入同版后才开始业务实现。 |
| 协议、媒体流或 SDK 有变化 | 用原生格式冻结版本、方向、报文、时序、错误、资源释放及兼容范围。提供方和消费者分别确认。可用固定替身开发，制品升级单独验证。HTTP 控制面另按所属仓规则处理。 |

## 常见误判与交接

- **一端已合、页面已写好。** 保留草稿，契约 PR 与业务 PR 分开。摘要不符时保留差异，回到源头修订，禁止手改本地 JSON。
- **旧候选已通过。** 换提交后重核影响和证据。缺独立 QA、输入漂移、漏跑或必验失败时标明待验或阻塞。日常后端按影响做 Mock 契约测试，真实环境和全量各需明确要求。前端功能回放默认不做视觉验收。
- **契约已达标仍习惯性“防御性加码”或混淆部署与产品需求。** 约定契约与必验门禁全部通过即视为验收与上线达标，直接交付或推进下一业务阶段，禁止惯性建议“再补一轮浏览器 E2E / 大文档收口 / 额外巩固阶段”。Docker 镜像与默认入口、Compose 编排、宿主机可选外部二进制（如 `ffmpeg`）和真机联调属于**部署或专项需求**，不是产品契约本身；未获要求时不得列为产品验收缺口或前置阻塞，仅在交接回执中如实标注范围边界。

暂停、换阶段或交接时，在回复或已有任务记录中更新一份可复制的摘要。区分用户提供的信息与实查结果，未知填“待核”。跨会话沿用这份摘要和可核实的记录。

> 需求与当前阶段 ｜ 已确认决定 ｜ 各仓候选、契约版本和证据 ｜ 自验、QA、CI 与未测项 ｜ 阻塞原因、责任方及下一步

## 调用示例

`$voglander-workflow 开发设备批量导入，失败行需要能重试。`

首轮先查已有批量接口和页面，列出重复行、权限、部分失败与重试的验收场景，请用户确认未决的业务规则。确认后再判断是否需要新契约。

## 同步维护

此文件在六仓使用相同相对路径和相同字节，以 `lunasaw/voglander` 主分支为维护入口，各仓运行时只读本地副本。同步后用 `git show HEAD:.agents/skills/voglander-workflow/SKILL.md | sha256sum` 核对六个副本一致。
