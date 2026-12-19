# 接口、模型与交付质量

[规范索引](README.md) · [门禁设计](gates.md) · [存量证据和退出条件](audit-map.md) · [数据边界](data-rules.md)

下列 V 号对应基线 `75f4d6ee`。各节末的验收项用于设计评审、受影响 PR 和独立验收。失败时报告编号、具体成员及差异，按该节修复，禁止直接更新期望。旧代码按证据逐项收敛，疑似项先验证，例外不得扩展到同包其他方法。

## API-01 既有外部行为优先

适用于所有模块的新增、内部替换、重构和缺陷修复。Java 签名不变也可能改变绑定、编码或权限。MUST 在修改前按消费者记录原版行为，用相同请求、数据、时区、认证身份和配置对比候选，保留业务语义、历史库和数据、部署入口与配置兼容。MUST NOT 让前端或外部系统调整以适应内部变化。

|边界|必须核对的可观察结果|
|---|---|
|请求|路径、HTTP 方法、路径变量、查询、Header、表单和请求体的名称、类型、必填性、默认值、重复值、缺失、空串与显式 null|
|响应|HTTP 状态、响应头、媒体类型、AjaxResult 的成功与失败结构、业务码和错误信息、字段名称和类型、嵌套、数组顺序、缺省与空值、枚举值、时间格式及序列化行为|
|分页与权限|页码起点、页大小和上限、排序、过滤、总数、空页与越界页。验证匿名、失效凭据、越权和授权身份的结果及写后状态|
|流与文件|既有 SSE、WebSocket 的事件名、消息结构、顺序、重连和断开行为。上传字段及限制、下载文件名和字节、已有分段请求、媒体流地址、内容、启停及释放|
|外部集成|GB28181、SIP、ONVIF、ZLM 等的标识、报文、回调顺序、超时、错误映射、状态回读及外部副作用|

**存量差分样本**。以下引用用于定位旧协议。不得照搬内部类型作为新增接口范本。

|案例|兼容适配与反例|
|---|---|
|V22 [DeviceController](../../voglander-web/src/main/java/io/github/lunasaw/voglander/web/api/device/DeviceController.java#L154)|保留 GET 的 page、size 路径变量和历史可绑定筛选字段，内部改 QO 后对照 Page 的全部实际输出与排序。禁止改用 POST 或直接切成 items/total。|
|V37 [ImageCollectionRegionRuleController](../../voglander-web/src/main/java/io/github/lunasaw/voglander/web/api/image/ImageCollectionRegionRuleController.java#L44)|原审计固定创建、详情、禁用三处 RuleDTO。关联回放覆盖 Capabilities、CreateCommand、Idempotency-Key、列表 RulePage、after 与默认 limit=50、401/403/404/409 及其余业务拒绝的 400 映射。禁止直接重命名内部 record 字段影响 JSON。|
|V38 [MediaNodeController](../../voglander-web/src/main/java/io/github/lunasaw/voglander/web/api/medianode/MediaNodeController.java#L74)|从 get、list 和按实体分页的真实绑定取字段集，逐项对比缺省、组合过滤与空结果。不可用新 Req 无声丢弃历史查询条件。|
|V51 [AlarmController](../../voglander-web/src/main/java/io/github/lunasaw/voglander/web/api/alarm/controller/AlarmController.java#L43)|保持确认请求的 id 与布尔结果。比较缺键、null、错误类型、额外字段、重复确认及最终状态，避免从 Map 换 Req 后无意收紧校验。|
|V29、V46|按 MODEL-01 比对拒绝条件、摘要和原始帧。只比业务对象相等会漏报。|

日常用同版 Apifox 脱敏输入和可控 Mock 数据，按[工作流 §5](workflow.md#后端独立验收)在进程内比较原版与候选接口的实际输出、权限与状态。文档或样例一致不能单独放行。保留差异及原失败证据。若修复必须改变行为，MUST 单列触发输入、旧结果、预期新结果、受影响调用者、风险与回退路径，暂停该项等待明确决策。安全风险同时升级处理，不在报告中复制敏感原文。

## WEB-01 新增 HTTP 入口

Web MUST 负责路由、认证授权接入、参数绑定、jakarta.validation 校验和表示转换。复用同域鉴权链，先验证资源访问权再执行操作。普通 JSON 采用类型化 Req、VO 和 AjaxResult，接口文档列明参数位置、默认值、权限、分页、错误及状态变化。文件、流及协议回调 MAY 按对应协议直接写响应，不能额外包装。新分页显式约定页码、大小边界和排序，返回同域分页 VO。普通列表沿用 `*ListResp` 的 total 和 items，按公开条件集中分页查询，不额外暴露仅内部使用的状态或键更新操作。按主键更新的请求必须校验非空 ID，经装配后把目标 ID 显式传入 Manager，不能仅依赖更新内容中的 ID。已有协议按 API-01 保持原样。

参考 [AlarmController](../../voglander-web/src/main/java/io/github/lunasaw/voglander/web/api/alarm/controller/AlarmController.java#L26) 的 getPage 及 [AlarmWebAssembler](../../voglander-web/src/main/java/io/github/lunasaw/voglander/web/api/alarm/assembler/AlarmWebAssembler.java#L47) 的 toListResp，简单查询由装配器转入 Manager，复杂业务交领域 Service。MUST NOT 在 Controller 组 Wrapper、执行 SQL、绑定 DO、泄露内部 record 或用无约束 Map 代替已知请求。V23 的跨表地图筛选应通过领域查询入口下沉。PR 检查映射方法的嵌套泛型、方法体和接口文档，验证正常、越界、未登录、越权及拒绝后无写入。V22、V37、V38、V51 先走 API-01。

## MODEL-01 模型和编码

- MUST 将 DO 保留在持久化和 Manager 内部，DTO 传递业务数据，QO 描述查询，Req、VO 管理外部契约。WebAssembler 负责协议转换，Manager Assembler 处理 DO 与 DTO。单值转换 SHOULD 复用现有 Converter。V34 [DeviceChannelManager](../../voglander-manager/src/main/java/io/github/lunasaw/voglander/manager/manager/DeviceChannelManager.java#L161) 的废弃转换应先对照字段、空值及默认值，再改用已注入的装配器。
- 内部不可变值 MAY 使用 record，局部辅助结构 MAY 用静态内部类。跨模块契约要有明确归属，禁止把内部结构直接绑定到新接口。枚举显式映射稳定值，禁止依赖 ordinal。共享常量按语义归属，局部常量留在使用处。
- 新业务显式 JSON 编解码 MUST 使用 FastJSON2，禁止另建 Jackson 或 Gson 工具。内部时间使用 LocalDateTime，新 Web 时间字段用 Time 后缀及 Unix 毫秒，转换固定业务时区。[AlarmWebAssembler](../../voglander-web/src/main/java/io/github/lunasaw/voglander/web/api/alarm/assembler/AlarmWebAssembler.java#L28) 保留旧查询时间字符串，dtoToVo 输出毫秒，不能批量替换输入格式。
- 旧编解码仅在原协议范围内保留。V29 [VisionPluginEventCore](../../voglander-service/src/main/java/io/github/lunasaw/voglander/service/vision/plugin/events/VisionPluginEventCore.java#L37) 对重复键、尾随值严格拒绝，[规范化及摘要](../../voglander-service/src/main/java/io/github/lunasaw/voglander/service/vision/plugin/events/VisionPluginEventCore.java#L202) 涉及递归排序和 SHA-256。V46 [VisionPluginEventReadController](../../voglander-web/src/main/java/io/github/lunasaw/voglander/web/api/vision/plugin/events/VisionPluginEventReadController.java#L60) 输出 UTF-8 流，保留 Last-Event-ID、limit 默认 50、retry 2000、id、vision-detected、data 和帧间空行。单批即关闭，空批也返回重试指示后关闭，保留 Cache-Control 的 no-store、X-Accel-Buffering 的 no 及编码失败的 503。

PR 检查新增依赖、导入与废弃调用，测试缺失、null、精度、跨时区、未知枚举、乱序键、嵌套数组及转义。拒绝结果、摘要、幂等回读或 SSE 字节不同即保留旧适配器，禁止全局切换消息转换器。

## ERR-01 业务错误与日志

全链路 MUST 区分业务拒绝、外部故障和系统异常。业务错误复用 [ServiceException](../../voglander-common/src/main/java/io/github/lunasaw/voglander/common/exception/ServiceException.java) 和 [ServiceExceptionEnum](../../voglander-common/src/main/java/io/github/lunasaw/voglander/common/exception/ServiceExceptionEnum.java)，新增前查重并记录含义与 HTTP 映射。适配器保留内部原因，Web 统一转换。参考 [GlobalExceptionHandler](../../voglander-web/src/main/java/io/github/lunasaw/voglander/web/exception/GlobalExceptionHandler.java#L74) 的 handleServiceException，认证失败、领域状态和默认业务响应分别核验。已有专用协议 MAY 保留独立响应映射。

MUST NOT 吞异常、把失败上报成功、记录令牌密码或直接回传底层异常。日志 SHOULD 用请求标识、callId 或任务 ID 串联事件，DEBUG 留脱敏诊断，INFO 记状态变化，WARN 记预期拒绝或重试，ERROR 记最终故障及安全处理后的原因。V20 [OnvifRegistry](../../voglander-web/src/main/java/io/github/lunasaw/voglander/web/api/onvif/OnvifRegistry.java#L84) 先区分唯一约束和其他完整性错误。V24 [未知异常回显](../../voglander-web/src/main/java/io/github/lunasaw/voglander/web/exception/GlobalExceptionHandler.java#L162) 单列安全与兼容冲突。验收注入重复、非重复约束和未知异常，检查日志脱敏及状态码、业务码、消息。任何旧错误语义变化走 API-01 决策。

## CFG-01 环境与启动

配置由消费模块绑定，入口选择环境。新增配置 MUST 明确默认值、合法范围、缺失和非法时的行为。凭据走环境专用安全来源。MUST NOT 硬编码实验地址、设备、口令或默认向生产库注入测试数据。示例和实验功能只在隔离环境明确启用，重复启动不得覆盖真实数据。

V60 [LabMediaPushService](../../voglander-integration/src/main/java/io/github/lunasaw/voglander/intergration/wrapper/gb28181/lab/LabMediaPushService.java#L70) 仅借鉴 enabled 显式为 true 才装配。V55 [StartupOfflineDeviceInitializer](../../voglander-web/src/main/java/io/github/lunasaw/voglander/web/config/StartupOfflineDeviceInitializer.java#L24) 的开关可参考，seed 的 Web 直接写库需按 ORM-01 收敛。V58 [Web](../../voglander-web/src/main/resources/application.yml) 与 [Test](../../voglander-test/src/main/resources/application.yml) 默认分别选择 prod 和 dev，先验证实际打包与加载顺序，不擅自合并。发布前在隔离数据源上按入口测缺省、关闭、开启、非法值和重启，核对生效配置、Bean、外连与数据差异。发现串环境即停止发布并修复配置来源。

## TEST-01 可核验的测试

新增 Java 测试 MUST 位于 [Web 测试根](../../voglander-web/src/test/java/io/github/lunasaw/voglander/)，使用 JUnit 5 和 `*Test` 后缀。V48 [LocalImageStorageServiceTest](../../voglander-web/src/test/java/io/github/lunasaw/voglander/intergration/wrapper/image/storage/LocalImageStorageServiceTest.java) 已迁入 Web 测试根。迁移前后核对同名方法的发现数量和执行环境。按[工作流](workflow.md)和[测试指南](testing/README.md)选场景。

- 日常用 MockMvc 等进程内入口发起请求。保留候选的参数绑定、校验、适用的认证授权链、被测业务逻辑、异常映射和序列化。Mock 数据、存储、缓存、时钟、设备、媒体和外部服务。断言响应与写后回读，拒绝后确认状态未变。禁止把样例作为被测实现的返回值。
- 接口 JSON Mock 依 [Apifox 规则](../../AGENTS.md#接口-json-mock)核对项目、分支、场景及导出版本，按原始字节比对独立脱敏副本的 SHA-256。缺场景先补契约。摘要不符时保留双方输入和失败证据，不手改本地 JSON 或期望，不改跑真实环境。
- 保留已有单元、集成和[架构测试](../../voglander-web/src/test/java/io/github/lunasaw/voglander/architecture/TaskContractDependencyArchitectureTest.java)及 GitHub 必需检查。仅用户明确要求真实验收时，按指定范围验证相应依赖，全量另需明确要求。契约通过不能代替实际 SQL、事务或缓存的执行证据。迁移与发布仍遵守 DB-01 的旧记录保留、失败恢复和幂等要求，V03 仅断言表存在不足。
- 并发使用受控屏障、超时和争用负例，断言真实终态。异步及 HTTP 使用唯一键和显式清理，关闭执行器、连接、订阅并清除数据与缓存，禁止依赖测试事务回滚。V33 [ShardDispatcherTest](../../voglander-web/src/test/java/io/github/lunasaw/voglander/manager/event/ShardDispatcherTest.java#L134) 的恒真断言应改为可观察的关闭结果，并证明不关闭时失败。
- 每轮按[选测清单](../../scripts/backend-regression/README.md)逐项对照候选、方法或场景、实跑、通过、失败、错误、跳过和未覆盖项。V11 显式开启却缺依赖须阻塞，V43 聚合统计不能证明选中方法执行。空选、漏跑、跳过、恒真、捕获失败后假通过均不得放行。在已定范围内补齐缺口后重跑关联项，契约、必需 CI 与真实验收分开记录。

## CODE-01 代码质量与退役

生产和测试使用 Java 17、四空格、io.github.lunasaw.voglander 下按模块与业务域组织包。MUST 沿用已有角色命名和扩展点。表实体、传输、查询、新增请求和输出按用途命名为 `*DO`、`*DTO`、`*QO`、`*Req`、`*VO`，已有 QueryDTO、Resp 不机械改名。Java EE 迁移项用 `jakarta.*`，JDK 自带的 javax 包不做文本替换。Lombok MAY 简化样板，检查生成的访问器、相等性及 toString，防止敏感字段泄露。方法 SHOULD 只负责一个可验证结果，注释记录不变量、并发前提与兼容原因。优先复用同域能力，仅将稳定且确有跨域消费者的工具放入 Common。

V44 [DeviceChannelManager](../../voglander-manager/src/main/java/io/github/lunasaw/voglander/manager/manager/DeviceChannelManager.java#L978) 按目录同步与在线状态的变化原因评审，保留事务和缓存边界，禁止仅按行数拆类或复制平行工具。正例可参考 [AlarmWebAssembler](../../voglander-web/src/main/java/io/github/lunasaw/voglander/web/api/alarm/assembler/AlarmWebAssembler.java#L33) 将单条转换复用于列表。V50 修订测试工具引用时检查链接和符号。V56 [BaseExcelConfig](../../voglander-client/src/main/java/io/github/lunasaw/voglander/client/domain/excel/dto/BaseExcelConfig.java) 与 V57 [RabbitMqConstant](../../voglander-common/src/main/java/io/github/lunasaw/voglander/common/constant/mq/RabbitMqConstant.java) 仅缺仓内消费证据，必须核对反射、配置、打包和外部消费者后再决定退役。临时方案须登记负责人、适用范围、退出条件和验证用例，禁止无开关进入生产。PR 静查命名、废弃调用和失效链接，人工核对重复职责，缺消费者证据时保留兼容入口。
