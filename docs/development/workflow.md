# Voglander 需求开发规范 — AI Agent 工作流

> 本文档面向 **AI Agent（Claude / Cursor / Codex 等）**，描述在 voglander 工程中处理一项需求从接收到交付的完整执行规范。  
> 项目约束见 [AGENTS.md](../../AGENTS.md)，编码与架构按[专项索引](README.md)执行。本文件负责开发流程和验收。

---

## 0. 工作流总览

```
需求输入
   │
   ▼
① 调研（Research）
   • 读相关代码：同类 Manager/Controller/Service/DO
   • 识别影响范围：哪些层、哪些缓存键、哪些协议
   │
   ▼
② Check 关键点 ◀────────────── 人工卡点（必停等确认）
   • 列出：需求理解 / 边界条件 / 影响层 / 协议红线 / 风险
   │
   ▼
┌──────────── 方案收敛循环（AI 自驱）────────────┐
│  ③ 输出技术方案                                  │
│  ④ 对抗式自审核（见 §3.2 检查表）                │
│     通过 → 退出循环                              │
│     未通过 → ⑤ 更新方案 → 回到 ③               │
│  同一问题失败 3 次 → 停止，诊断根因，换思路       │
└──────────────────────────────────────────────────┘
   │
   ▼
⑥ TDD 实施
   • 红：先写测试（失败断言）
   • 绿：最小实现通过
   • 重构：测试保持绿
   • 验收门控（见 §5）
   │
   ▼
⑦ 实施报告
   • 改动清单 / 测试证据 / 遗留项与风险
```

---

## 1. 阶段一：调研

### 1.1 必读文件

| 必读 | 目的 |
|------|------|
| [专项索引](README.md) | 按受影响领域选读 |
| 同业务域的现有 Manager + Service + DO | 识别命名约定、缓存键格式 |
| `voglander-common` 中对应枚举/异常 | 确认 `ServiceExceptionEnum` 是否已有对应类型 |
| `sql/` 或已有 schema | 了解 DB 约束（UNIQUE KEY、索引） |

### 1.2 影响面评估

运行如下搜索，在 codebase 中定位所有相关引用后再动笔：

```bash
# 定位相关类
grep -rn "XxxDO\|XxxDTO\|XxxManager\|XxxService" --include="*.java" .

# 确认缓存键使用
grep -rn "CacheConstant\|CACHE_KEY" --include="*.java" .

# 确认协议相关代码（不得随意改动）
grep -rn "gb28181\|sip-gateway\|SipLayer\|ServerCommandSender" --include="*.java" .
```

### 1.3 协议层侦测

若需求涉及以下任一关键词，**直接进入附录 B（协议红线）**：

`gb28181` / `sip` / `invite` / `register` / `catalog` / `deviceId` / `channelId` / `callId` / `PTZ`

---

## 2. 阶段二：Check 关键点（人工卡点）

给出结构化确认列表，格式如下：

```
## Check 关键点

### 需求理解
[用一段话复述需求的核心目标，明确不包含什么]

### 影响的层
- [ ] Repository（是否需要新表/新字段/新索引）
- [ ] Service（是否新增/修改业务逻辑）
- [ ] Manager（是否需要新的编排方法）
- [ ] Web（是否需要新 API 或修改现有 API）
- [ ] Integration（是否影响 GB28181/ZLM/外部集成）

### 边界与约束
- 哪些现有逻辑不得变动（协议标准 / 公共 API 兼容性）
- 是否触碰 GB28181/SIP 协议层（如是，见附录 B）

### 技术选型 / 风险
- [说明可能的技术风险、破坏性变更、依赖问题]

### 人工确认项
[此处列出需要你拍板的决策点，其余 AI 自驱]
```

**人工确认完成后，AI 继续进入方案循环。**

---

## 3. 阶段三：方案设计循环（AI 自驱）

### 3.1 方案模板

```
## 技术方案 vN

### 改动范围
[模块 → 文件 → 方法级清单]

### 数据模型
[新表/新字段/索引，或说明"无变动"]

### 分层实施顺序
按实际依赖选择 Common / Client → Repository → Manager → Integration → 领域 Service → Web。仅实现受影响的部分。

### 关键代码变更
[伪代码或关键片段]

### 测试方案
[每层测试类型 + 关键断言]
```

### 3.2 对抗式自审核检查表

每版方案必须过以下检查表，**所有 ❌ 须修复后才能退出循环**：

#### 架构合规

- [ ] 对照[模块边界](../architecture/boundaries.md)分别核查 POM、运行调用、SPI 回调和模型。简单 CRUD 由 Controller 调 Manager，复杂流程经领域 Service 编排。两条路径都禁止上层直调持久化接口。
- [ ] 对照[接口与模型](api-rules.md)检查 Req、VO、装配器、时间与序列化。存量协议先固定输入输出，兼容性冲突单独确认。
- [ ] 对照[数据规则](data-rules.md)检查条件 Lambda、事务、唯一约束竞争、缓存提交后失效和锁释放时点。

#### 异常与校验

- [ ] 抛 `ServiceException` 前确认 `ServiceExceptionEnum` 已有对应类型（无则先补）
- [ ] Web 使用 Jakarta Validation，领域校验复用现有断言与业务异常
- [ ] 异常保留原因，明确失败、补偿或可验证的降级，不能仅记日志后报告成功

#### Integration 层（如涉及）

- [ ] Wrapper 统一走 `WrapperExceptionHandler.executeWithExceptionHandling`
- [ ] 检查 ResultDTO 成败与 data。WrapperExceptionHandler 对空结果或异常生成失败对象，不得仅检查对象非空
- [ ] 无业务逻辑混入 Wrapper（职责单一：仅参数校验 + 异常捕获）

#### 协议层（如涉及，参见附录 B）

- [ ] GB28181 编码/字段/寻址严格对齐标准，**不猜测**
- [ ] lab 路径下的非标约定 **未渗透** 到非 lab 路径
- [ ] `VoglanderBusinessNotifier.notify()` 保持 `@Async("sipNotifierExecutor")`

### 3.3 退出条件

方案满足以下全部条件方可退出循环：

1. 3.2 检查表全部通过（无 ❌）
2. 方案完整覆盖需求范围（含边界场景）
3. 不引入新的架构违规或依赖问题
4. 测试方案明确，每层测试类型已定

---

## 4. 阶段四：TDD 实施

### 4.1 实施顺序

严格按分层从底向上实施，每层"红绿重构"后再进入下一层：

```
Common / Client → Repository → Manager → Integration → 领域 Service → Web
```

> 按依赖实施，不要求给简单 CRUD 补领域 Service。

### 4.2 测试位置（强制）

**所有测试统一在：**

```
voglander-web/src/test/java/io/github/lunasaw/voglander/
```

对应包路径示例：

```
.../voglander/
  manager/         ← Manager 集成测试
  service/         ← Service 单元测试
  web/controller/  ← Controller 单元测试
  integration/     ← 外部集成测试
  repository/      ← Repository 集成测试（如需）
```

### 4.3 分层测试规范

| 层 | 测试类型 | 注解 | 依赖方式 | 事务 |
|----|---------|------|---------|------|
| Controller | 纯单元 | `@ExtendWith(MockitoExtension.class)` | `@Mock` + `@InjectMocks` | 无 |
| Service | 纯单元 | `@ExtendWith(MockitoExtension.class)` | `@Mock` + `@InjectMocks` | 无 |
| Manager | 集成 | `@SpringBootTest` + `BaseTest` | 真实 Bean | `@Transactional` |
| Repository | 集成 | `@SpringBootTest` + `BaseTest` | 真实 DB | `@Transactional` |

**禁止在以下场景使用 `@Transactional`：**
异步方法（`@Async`）/ HTTP API 测试 / Hook 回调 / 定时任务  
→ 改用 `@BeforeEach`/`@AfterEach` 手动清理，用时间戳+线程索引保证并发隔离。

### 4.4 Manager 集成测试模板

```java
@SpringBootTest
class XxxManagerTest extends BaseTest {

    @Autowired
    private XxxManager xxxManager;

    @Autowired
    private XxxService xxxService;           // IService 真实 Bean

    @MockitoBean
    private XxxAssembler xxxAssembler;       // Assembler Mock，用 thenAnswer 双向转换

    private Long createdId;

    @BeforeEach
    void setUp() {
        // Mock Assembler 双向转换
        given(xxxAssembler.dtoToDo(any())).thenAnswer(inv -> /* 转换逻辑 */);
        given(xxxAssembler.doToDto(any())).thenAnswer(inv -> /* 转换逻辑 */);
    }

    @AfterEach
    void tearDown() {
        if (createdId != null) {
            xxxService.removeById(createdId);
            createdId = null;
        }
    }

    @Test
    @Transactional
    void testAdd_success() {
        XxxDTO dto = buildTestDto();
        createdId = xxxManager.add(dto);
        assertNotNull(createdId);
        XxxDTO result = xxxManager.get(new XxxDTO().setId(createdId));
        assertEquals(dto.getXxxField(), result.getXxxField());
    }
}
```

### 4.5 测试质量标准

**关键路径必须覆盖（强制）：**
- Manager 层的 add/update/delete/get/getPage
- Service 层的核心业务判断分支
- Wrapper 层的异常处理路径

**可以不覆盖（允许）：**
- 纯 Getter/Setter DTO/DO 模型
- 简单 passthrough 方法（无逻辑直接转发）
- 配置类、常量类

**重构优先于补测试：**
- 逻辑复杂难测 → 先重构拆小方法，再写测试
- 不为刷覆盖率写无意义 assertion

---

## 5. 阶段五：验收门控

### 按 Issue 确定门控范围

**小 Bug 每次只跑关联测试。** 复现、开发自验、独立 QA、返修复验、提交、提 PR 和合入 `dev` 使用同一选例依据。所有 GitHub 必需检查仍须通过。

1. 在私有场景登记表写清原始失败、受影响的接口、业务状态、直接依赖和判断依据。选定具体测试方法或 Apifox 场景 ID，缺自动化先补，保留修复前的失败证据。没有接口变化时按可观测的受影响行为登记。
2. 对候选用相同输入验证原失败及直接相关的成功、权限和拒绝路径。写操作逐步回读状态，拒绝后确认未改变。依赖使用合成数据和隔离实例。天眼工作台、视觉任务业务及相关跨页流程暂缓，保留既有测试与必需检查，暂缓项不计通过。
3. 依据[选测清单](../../scripts/backend-regression/README.md)登记变更文件、选例理由、方法和依赖。核对本轮报告的实际执行、通过、失败、异常、跳过及缺项。没有匹配、旧报告、漏跑或跳过均不得通过。修复后只重验关联项，影响扩大时只补新增项。
4. 日常小修不追加全量 Maven、JaCoCo 聚合、Apifox 全集或跨端回归。独立 QA 核对候选完整 SHA、相同 JSON 摘要和实际证据，单端变更仅验受影响端。CI 离线资产检查与私有业务验收分开记录。

超出小修范围的常规开发仍保留原构建和回归要求。完整回归使用 `mvn clean compile`、`mvn test` 和 `./generate-coverage-report.sh`，或按[全量入口](../../scripts/backend-regression/README.md)在同一候选运行完整流程。编译或测试失败先修复，禁止注释测试或添加 `@Disabled` 绕过检查。

**通过标准：**

| 门控 | 标准 |
|------|------|
| 编译 | 零错误，零 unchecked warning（新增代码） |
| 现有测试 | 本轮范围内逐项通过，保留既有必需检查 |
| 新增测试 | Manager 关键路径覆盖，Service 核心分支覆盖 |
| 代码质量 | 无 `TODO`（未绑定 issue）、无 `System.out.println`、无魔法字符串 |
| 协议层 | 涉及协议的改动须有对应协议合规说明注释 |

### 执行环境与验收范围

派单和回执须写明实际执行器，以下名称不可互换。

| 名称 | 执行位置与隔离方式 |
| --- | --- |
| 云端 Codex | Codex 在选定的云环境中运行，每个任务必须使用独立会话和隔离的工作副本。涉及代码变更时，按需新建分支。 |
| 本地 Codex | Codex 在用户的 Mac 上运行。本地验收依赖放入隔离 Docker 环境，需要浏览器时使用启用沙箱的原生浏览器。 |
| 云电脑 | Dot 直接在自己的云机器上操作，未另行启动 Codex 执行器。 |

先检查实际 diff，列出受影响的组件、制品、配置及执行路径，再选择能观察到变化的正式入口。每个新候选都须核对完整 head SHA，由独立 QA 针对该 SHA 留下结论。复用已有通过回执前，逐项核实其覆盖范围及上述条件等价，记录链接和依据。只补验已变化的边界和证据缺失、失效的部分。

#### 后端独立验收

涉及设备或媒体时，开发与独立 QA 默认按[公共环境与验收选项](../../.agents/skills/voglander-development/references/e2e.md#公共环境)复用 Mac 的 `vog-shared`。常驻合成流可共享，国标单通道串行使用。公共后端固定版本，验收仍要核对实际运行的候选。需要独占上级、Hook、写入或故障注入时，复用同版镜像另起隔离实例。普通 API 不引入这些依赖。

后端开发和独立 QA 分别用合成数据、隔离库和独立运行目录，通过 Apifox、HTTP 客户端或集成测试调用正式装配的候选服务。核对成功、拒绝、异常和状态回读，记录候选摘要、实际命令、期望、实测和清理结果。涉及认证时须经过真实过滤器和拦截器，单独调用 Controller 的结果另记。Mock 只用于约定输入和隔离外部依赖，不能代替被测业务或指定要验的真实依赖。

接口样例按[仓库 Mock 规则](../../AGENTS.md#接口-json-mock)在 Apifox 维护。核对项目、分支、接口、场景和选择条件，保留原输入，依据业务约定和真实响应修订，按原 ID 回读并核对原始字节。权威记录已正确时，交接版本、摘要和副本差异。后端不代改前端副本。

[端到端验收](../../.agents/skills/voglander-development/references/e2e.md)按本节确定范围。仅验后端时记录后端候选 SHA 或制品摘要，涉及前端时另记匹配的前端 SHA。除非用户指定前端验收或联调，不启动前端工程、页面自动化、截图比对或跨端回归。用户明确要求时，由前端对受影响的行为运行组件或浏览器自动化。UI 测试可以使用 Apifox 模拟响应，接口契约须另有验证证据。前端验收单独记录，不阻塞后端独立结论。

拉流无画面、断流或重开异常时，用 FFmpeg 对同一隔离源和 ZLM 代理输出分别限时解码，明确选择视频轨，记录协议、尺寸、实际帧数、帧时间或摘要、退出码和错误。结合相同流标识的建流请求、ZLM 在线状态、Hook、停流与回收结果定位问题。上游失败先排查输入。上游正常而输出异常时检查代理和传输。仅 HTTP 成功、拿到 URL 或探测到视频轨都不能证明出帧。验收目标明确包含 WebRTC 首帧时，用独立协议客户端或后端实验台采集真实呈现证据，无需启动业务前端。

#### 按场景选择验证方式

| 场景 | 验收动作与证据 |
| --- | --- |
| 纯文档 | 独立审阅 diff、链接和示例，记录文档检查结果。纯文档及其他简单低风险改动可凭独立审阅及覆盖变更的有效证据通过。文档验收无需部署、启动环境或全量重跑。 |
| 同一 SHA 重复提交回放验收 | 核对正式入口、制品、配置和路径。已有通过回执覆盖同一范围时，链接回执并说明等价依据；仅补证据缺口。 |
| 视觉后端功能 | 正式验收派给用户 Mac mini 上的本地 Agent，在隔离 Docker 中以合成数据通过真实应用接口验证本次变更：插件任务、事件归档、回放接口与授权边界等。云端验证仅作预验或补充证据，不能替代本地验收。默认不测模型识别准确率，不跑前端、GPU 评估、解码或全量播放链。 |
| 实测首帧时延 | 在最小隔离链路上从正式请求计时至真实首帧显示，记录条件、结果和候选制品。涉及解码或传输变化、黑屏、错帧或新集成时，同样只启动观察本次端到端结果所需的组件，并为该结果留新证据。 |
| 本地 Docker 测试端口被占用 | 自动选择可用的回环端口，同步容器端口映射及适用的 WebRTC 通告端点，核对实际绑定并从测试客户端验证连通。使用独立测试资源，结束时只清理本次资源。 |

端口冲突时不得等待固定端口、停止或覆盖现有服务，也不得放宽沙箱。启动器若写死端口，可使用单独纳入版本管理的测试专用覆盖配置，记录其版本、基础配置和实际映射，保持相同的安全和隔离条件。测试回执不授予部署权限。

在正式 PR 顶层回执中写明完整候选 SHA、变更范围、实际执行的检查及结果、复用的通过回执链接及等价依据，并列出未测项。开发、CI 和独立 QA 分别记录；仅对有证据的阶段填写通过。

如用户明确批准本批免验收后先合并，记录一次性例外，不标记未做的验收为通过，也不改变后续视觉正式验收的环境与范围。

---

## 6. 阶段六：实施报告

完成后输出以下格式：

```markdown
## 实施报告

### 改动清单
| 文件 | 改动类型 | 说明 |
|------|---------|------|
| XxxManager.java | 新增 | 增加 addXxx() 模板方法 |
| ...             | ...  | ... |

### 测试结果
- 新增测试：X 个
- 选例依据与范围、命令、实际执行数、通过数、失败及异常数、跳过或缺失项及原因
- 关联方法或场景 ID、权限校验和状态回读、未测项、GitHub 必需检查与独立 QA 状态
- 覆盖关键路径：[列举]

### 验收证据
[关键测试输出截图或日志片段]

### 遗留项与风险
- [未完成项 + 原因]
- [已知风险 + 建议处置]
```

---

### 收到 PR 提醒：先核对原需求的剩余步骤

协调人收到有效的 PR 评论、验收或合并事件后，**先回答：“如果这一步完成，原需求还需要做什么？”** 回读原需求、原 Issue、HiFox 原卡及关联 PR，逐项对照验收条件，区分本阶段完成和原需求完成。

- 有下游：在原卡记录下一步、负责人、前置条件和复查时间；已获授权且条件齐备时，从现有唯一入口推进，先查是否已有运行以免重复，之后读回实际运行记录。没有运行记录，不得写「已开跑」；仅排队就写「已排队」。
- 有阻塞：保留原需求未完成，记录明确卡点、负责人、恢复条件和下次复查；定时对账负责查漏，不另开派发入口。不因 PR 已合并而跳过后续验收、部署授权或版本检查。
- 无下游：只有原需求的验收条件都满足且证据可回读，才关总任务；子 PR 或子任务可以按自身范围结案。
- 验收阶段收到修改要求后，在已获授权的目标验收环境部署对应候选，并从用户实际使用的入口复验改动及关键保留项。记录环境、提交或镜像摘要、实测结果和回滚点。PR、CI 或隔离验证通过不能替代目标环境实测；缺授权或未部署时，保留「待部署验收」。正式发布和生产切换仍是独立步骤。

例：模拟器 PR 合并只代表首版进主干，不代表 Voglander 已换用独立模拟器。后续仍需核对单台接入是否实际运行、注册／目录／出画／停止回收是否通过；如需切换现役，另核对授权和切换结果。

## 附录 A：分层开发检查表

开发新功能前，按此清单逐层确认：

### A.1 Repository 层
- [ ] 需要新表时核对三方言建库和增量脚本，按 DB-01 验证旧数据保留
- [ ] 新字段 → 加到 DO 并用 `@TableField`，依赖 DB 默认值，不硬编码
- [ ] 缓存键 → 在 `CacheConstant` 或同类常量类定义，格式：`业务:主键/唯一字段`
- [ ] 索引 → 按查询频率评估，UNIQUE 约束须在 Manager saveOrUpdate 前处理

### A.2 Service 层
- [ ] 领域 Service 组合 Manager 与适配器，持久化接口单独识别
- [ ] 主接口用 `*DTO` 参数
- [ ] 业务异常抛 `ServiceException`（先确认 `ServiceExceptionEnum` 已有对应类型）

### A.3 Manager 层
- [ ] 按场景复用已有模板，避免添加未使用的操作：`add` / `updateById` / `get` / `deleteOne` / `deleteBatch` / `getPage`
- [ ] 提交成功后清主键、旧新业务键和相关集合
- [ ] 公开方法无 DO 泄露

### A.4 Web 层
- [ ] Controller 入参为 `*CreateReq` / `*UpdateReq` / `*QueryReq`
- [ ] 经 WebAssembler 转 DTO/QO 后传 Manager 或领域 Service
- [ ] 新增普通 JSON 接口用 AjaxResult，流、文件及已有协议按 API-01
- [ ] 类加 `@Tag`，方法加 `@Operation`，参数加 `@Parameter`
- [ ] 用 `@Valid` 开启参数校验

---

## 附录 B：协议红线（不可突破）

> 以下协议红线与 API-01 同时适用。冲突必须单独决策，禁止自行改变现有报文。

### B.1 GB28181 编码规范

**GB28181 设备编码与通道编码是独立的 20 位国标编码，结构：**
```
行政区划(6) + 行业(2) + 类型(3) + 序号(9) = 20 位
```

**严禁：**
- `channelId = deviceId + "后缀"` 拼接推断
- 通过前缀截断/模式匹配判断从属关系
- 从属关系从 Catalog 目录的 `ParentID` 字段读取，不推断

### B.2 SIP 寻址

- Request-URI / To / SDP / Subject 的字段内容严格按 GB/T 28181 标准
- 不可凭感觉硬编码格式——拿不准查标准原文或 `sip-gateway` 框架实现

### B.3 Lab 路径例外

- `wrapper/gb28181/lab/` 内为非标约定（如模拟通道 `clientId + 两位序号`）
- **仅限 lab 自环使用**
- 注释须写明 "**非 GB28181 标准，仅用于 Protocol Lab 自环测试**"
- 真相源单点收口于 `LabChannelHolder`，禁止在 lab 外路径复用

### B.4 业务通知器

```java
// 必须保持，不得删除此注解
@Async("sipNotifierExecutor")
@Override
public void notify(GatewayEvent event) { ... }
```

不得继承 `AbstractProtocolBusinessNotifier`（其 `notify()` 为 `final`，`@Async` 代理失效）。

### B.5 配置启动

- `ApplicationWeb` 必须保留 `@EnableSipServer`
- `start/ServerStart`（CommandLineRunner）不可删除——全工程唯一的 `addListeningPoint` 调用处

---

## 附录 C：常见陷阱速查

| 陷阱 | 后果 | 正确做法 |
|------|------|---------|
| `new LambdaQueryWrapper<>(entity)` | null 字段污染查询条件 | `new LambdaQueryWrapper<>()` + condition 链 |
| Controller 直接收 DTO | 破坏分层约定 | 用 `*Req`，经 `WebAssembler` 转 DTO |
| 集成测试用 `@Transactional` 覆盖异步场景 | 事务不回滚，测试通过但生产失败 | `@BeforeEach`/`@AfterEach` 手动清理 |
| Manager 公开方法返回 DO | 上层拿到 DO 直接操作 DB | 返回 DTO，DO 保持 private |
| 时间字段用 `Date` / `Timestamp` | 序列化不一致 | DO/DTO 用 `LocalDateTime`，VO 用 Unix 毫秒 |
| 新增 Jackson 或 Gson | 偏离统一编码 | 新增用 FastJSON2，存量按 MODEL-01 先证等价 |
| `saveOrUpdate` 不先查重 | UNIQUE 约束异常 | 业务键预查后仍须处理并发唯一约束冲突 |
| 同类调用绕过缓存代理 | 实际不命中 | 新单对象查询优先 Repository。V16 先验证现有 Bean 代理及双键失效 |
| SIP 会话 `@Transactional` | 长事务 MySQL 锁等待 | 手动清理 + 唯一键并发隔离 |
