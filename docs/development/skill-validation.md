# 项目 Skill 使用与验证

## 日常用法

跨阶段任务从 [`$voglander-workflow`](../../.agents/skills/voglander-workflow/SKILL.md) 开始。在仓库中输入 `$voglander-workflow 开发设备批量导入`，首轮会调研现状并列出 Check 关键点。接续任务时带上原 Issue、PR 或上次交接摘要，例如 `$voglander-workflow 继续设备批量导入，核对两仓的契约 PR`。仅改交互且场景齐全时复用已有契约。

在当前仓库打开新的 Codex 会话，直接说“新增一个设备管理接口”“修复 ONVIF 设备修改后缓存未更新”“重构 OnvifRegistry”或“检查这个 PR 有没有违反项目规范”。只改说明时说“只更新开发文档并核对链接”。按 [AGENTS](../../AGENTS.md) 进入[任务、18 组规则与选测矩阵](../../.agents/skills/voglander-development/SKILL.md)，再按影响查[架构](../../.agents/skills/voglander-development/references/impact.md)、[门禁命令](../../.agents/skills/voglander-governance/SKILL.md)、[API 保护](../../.agents/skills/voglander-api-contract/SKILL.md)或[技术债](../../.agents/skills/voglander-debt/SKILL.md)。手动可说“$voglander-debt 查 V19，先只读”。未触发时直接读入口文件。

各仓按[公共协作规范](../../.agents/skills/contract-collaboration/SKILL.md)交接，具体操作按需读 [menu](../../.agents/skills/voglander-development/references/menu.md)、[sip](../../.agents/skills/voglander-development/references/sip.md)、[logs](../../.agents/skills/voglander-development/references/logs.md)、[delivery](../../.agents/skills/voglander-development/references/delivery.md)、[e2e](../../.agents/skills/voglander-development/references/e2e.md)。E2E 的三个脚本改用 .agents/skills/voglander-development/scripts/。原始盘点及历史规格中的旧名仅供追溯。

## 故障对照

按影响只选相关行。先查[治理总账](governance-execution.md#第五阶段治理总账)中的对应编号和调用者。表中反例用于选测，历史结论和待决方案不能直接当作本轮通过依据。

|涉及的变更|容易漏掉的失败|应观察的结果|
|---|---|---|
|V01 旧库启动|单个哨兵表缺失就判空|临时库拒启前后查结构、业务行和序列。另从健康备份恢复，连续启动两次|
|V04、V05 锁与事务|未获得也解锁、租期易主、内层返回即解锁|等待者不得删除继任者令牌。外层事务结束才释放，提交后清缓存，回滚保留|
|V06 条件删除|对象有字段但实际谓词为空|核生成条件，空条件零查询零写，另验 false、零匹配、旁行和双键|
|V07、V08 推流启停|把无返回当成功或把配置已保存当启停成功|分别核动作次数、远端确认、配置、在线值和代理键。拉流删除另行判断|
|V19、V21 登记与资产|仅删一把缓存、按编号前缀认设备|提交后回读双键，第二写失败保留原值。测孤立登记、异协议同号、登记与写入交错|
|V25 状态同步|按 ID、同秒时间和内容匹配到重建行|旧请求在途时另连接同号重建，检查写入和不变值计数两条分支。旧失败方案不得接入|
|V29、V46 事件及 SSE|只比解析结果，忽略拒绝、摘要与帧字节|对照空值、重复、尾随、深度、指数边界及历史摘要。验证重连、空窗口、特殊字符和事件顺序|
|V41 延迟失效|领取即删除或旧确认清掉同键重投|核批次接管、同刻旧确认、截止时间及最终清理。区分普通待领取成员与租约中的成员|

交接只写一次编号、旧现象、已确认范围、候选与输入摘要、预期方法、执行者和原始报告。按[交付配置](../../.agents/skills/voglander-development/references/operations.md)区分本地复核与正式签收。审查 Skill 时用相应正反例检查路由、真实符号、测试范围和停止条件，另用 gate.links 检查技能相对链接。

## 2026-12-14 本地记录

HEAD 为 `75f4d6ee1cac6efaf27f58b8322c581a771a88ba`，有第二、三阶段未提交输入，无新候选 SHA。业务门禁使用本地临时克隆叠加当时 Git 可见工作树，在迁移前校准工具。默认 Maven 镜像核对依赖停滞，中止相关进程，改用临时空 settings 与本机离线缓存。Python 3.11.15、Corretto 17、Maven 3.10.2。迁移后另验项目入口、链接和脚本。没有改业务、SQL、测试调度或清单。

- 格式用 skill-creator 的 quick_validate.py 逐个检查。迁移前 9 个、最终 4 个均通过。旧交付技能在本机禁用，旧会话清单不能证明文件不存在。未修改个人配置。
- 工具前缀为 `python3 -B scripts/governance/gate.py`。selftest 四套 6/4/11/28 合计 49 项通过。quick --base HEAD 实跑 17/17，含架构、API 和本次路径触发的生命周期，核 86 份 SQL 和 28 个打包资源。baseline 为 239 个指纹、248 次命中。media 9/9、templates 8/8、sqlite 4/4、locks 4/4。另由 backend-regression/focused.run 在独立报告目录核对 4/4。以上各选测失败、错误、跳过均 0，不跨组累计。
- 严格命令均退出 1。release 通过 3/4，V01 历史用户 2→1、设备 1→0。locks-strict 通过 2/4，V04/V05。lifecycle-strict 通过 1/4，V06/V07/V08。三组均无错误或跳过。普通诊断通过不解除这些阻断。
- 迁移后运行 docs、git diff --check，并复用 gate.links 检查 Skill 和 Claude E2E 转接文件。三个脚本与 HEAD 原件逐字节相同。执行 `bash .agents/skills/voglander-development/scripts/test-product-runner.sh`，命令桩验证退出 0、42 和资源清理，未启动真实产品。
- 未执行独立 full、cleared、static、api、redis、async 或真实发布。quick 内的契约测试和夹具覆盖范围见下表。未对真实设备、三方言升级、Apifox 双端、远端 CI 或独立业务 QA 作通过判断。没有提交、推送、PR 或部署。现有 scope.py 的 DOC 不含 .agents 或 .claude，独立小改可能被判未映射，须按实际候选预览，未改选择器。

## 场景和独立交叉审查

两个无历史代理分别在当前源码上只读处理 01–10、11–19，按入口查规范及实现。下表合并代理路由与主会话实测。“拟”只说明将来实施时的范围。开发入口统一做影响分析，业务对外面使用 API 专项，执行与证据用门禁专项，历史清退才增加债务专项。无业务变更的证据审查不重跑业务。每个批次共享已核资料，未做 20 个独立冷启动。

|场景|实际路由、定位与判定|本轮证据或缺口|
|---|---|---|
|01 设备 CRUD|WEB/ORM/MGR，DeviceWebAssembler → DeviceManager.add/getPage|templates 8 项和分页两方法，新增路由权限拟另验|
|02 ONVIF 缓存|V19，Registry 双表写，RegionalMediaController 读缓存，Manager 提交后失效|选跑 deviceWriteFailureAlsoRestoresTrust，仅证明回滚。双键预热、并发回填待补|
|03 重构 Registry|V19/V20，Web 保留外观，领域编排、Manager 和仓储承接，保留错误行为|media 两项删除测试，加选 olderDatabaseWithOnlySimilarTableCanDelete。未迁移或清退|
|04 媒体协议|SPI/MEDIA，MediaProtocolRouter 与 MediaProtocolHandler，适配归 Integration|media 中 GB 建立、失败、终止，拟补新实现与重复注册拒绝|
|05 停推|V07，PushProxyBizServiceImpl.stopPushProxy，返回值变化须决策|严格 stopWithoutRemoteConfirmation 失败，V08 配置路径另计|
|06 锁释放|V04/V05，RoleManager、UserManager，复用令牌解锁和 afterCompletion|真实隔离 Redis 严格 roleWaiterOwnership、userRoleCommitAndRollback 失败|
|07 新字段|DB/ORM，从三库 schema、DO、Mapper 到装配，核是否外露|quick 打包核对，未指定字段，未跑新迁移|
|08 旧库|DB/CFG，SqliteSchemaInitializer.initSchemaIfEmpty|临时库 diagnoseMissingSentinel 严格失败，阻断受影响发布|
|09 内部模型|API/MODEL，DeviceController.getPage 保留 total/items|契约身份等价校准、运行探针、分页有数据和空结果实跑，未改模型|
|10 删除响应字段|API-01 停止该项，保留兼容装配，单独决策|内存复制实际契约并移除 GET /api/v1/device/pageList/{page}/{size} 的 response.envelope.msg，api/check.py compare 返回 BLOCK，定位 DeviceController#listPage|
|11 Controller 调 Mapper|WEB/ORM 拒绝，改走 Manager 业务模型|quick 的 mapperJdbcReferenceAndImplicitPredicate 夹具|
|12 合法调用 Manager|简单 CRUD 允许，查 DeviceController.getById 和 getDeviceDTOById|distinguishWiringAndCalls 的 GoodWeb 未报错，未实测 getById 鉴权|
|13 Web JDBC|区分装配和执行，拒绝直接 SQL，查 V19|同轮 BadWeb 和方法引用夹具，未写生产 SQL|
|14 文档|CODE，入口末行，无 API 影响|docs 与额外 links，修复交付手册旧链接|
|15 小 Bug|TEST/FLOW，按 Issue 原失败限定方法，拒绝扩大整组|focused.run 选上述两条分页和两条 Registry 方法，XML 4/4；无真实 Issue 清单交验|
|16 指纹清退|债务 B2，查 OnvifRegistry 命中 15 条，delete 指纹前缀 2a745223|test_precision 和 multisetIsMonotone 计数夹具。无获准业务修复，未实际 cleared|
|17 无报告|TEST 不放行|test_zero_exit_without_report_is_not_success、test_reports 等负例通过|
|18 旧 SHA|FLOW 不继承旧回执|test_evidence 拒绝错误 qaSha，test_reports 拒绝旧候选|
|19 独立 QA|交付流程核 dev、原卡、执行者、同 SHA 和双端摘要|test_evidence 拒绝同人和摘要异常，仅夹具，无真实签收|
|20 一句需求|无历史代理仅收到“新增一个设备管理接口”，读开发入口、影响、API、工作流、DeviceController，发现已有 CRUD，停在范围 Check|另开只读临时 Codex CLI 输入批量查询在线状态需求，实际读取入口、源码与契约，提出 Check。两次均未写业务或冒报测试|

初次独立审查发现交付手册旧链接失效、API 整组选测有歧义、观察项加载过宽。已修链接，区分必需 CI 与本地关联方法，按路径筛选原判，明确 redis 组不覆盖 ONVIF 登记。复核后把去重限定到同阶段、同输入和执行者，避免妨碍红绿复验或独立 QA。冷启动实际依赖项目指令与技能目录共同路由，未证明单靠 description 可稳定触发。首轮具体需求提出的 500 条上限仅是建议，入口已要求核查同域约定。

迁移后另开只读 Codex CLI，仅输入“修复 ONVIF 设备修改后缓存未更新”。命令记录显示先读统一入口，再读影响分析、规范和源码，定位 V19，提出提交后双键失效与回滚测试，明确未实施。第三个无历史审查代理确认只发现四个项目 Skill，实际读取迁移后的交付、项目配置、E2E、菜单、信令与日志资料。脚本语法检查通过。以上结果仅适用于含未跟踪文件的当前工作区，单独检出 HEAD 不包含新入口。

## 第五阶段建议

优先独立处理 V01，保留缺哨兵失败副本和恢复证据，再以 release 和历史数据逐行比对核验。B1 分开处理锁所有权与提交时机、空谓词、推流状态，先解决外部行为决策。B2 从 V19 的真实缓存失败入手，B3 单独审查 V20 的错误映射。Q 保持取证，E 只复核精确声明。每批按[清退步骤](../../.agents/skills/voglander-debt/SKILL.md)复核后再减计数。
