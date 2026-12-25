# API-01 与 ERR-01 实施及复现

## 入口与判据

在仓库根目录使用 JDK 17、Maven 和 Python 3。日常执行 `python3 -B scripts/governance/gate.py api`，包含当轮 Surefire 对账。单项复现命令如下。

```sh
mvn -B -pl voglander-web -am -Djacoco.skip=true -Dsurefire.failIfNoSpecifiedTests=false -Dtest=ApiContractTest,ApiRuntimeProbeTest test
python3 -B scripts/governance/api/check.py selftest
python3 -B scripts/governance/api/check.py diff
python3 -B scripts/governance/api/check.py protect "$BASE_SHA" --register
python3 -B scripts/governance/api/replay.py "$BASE_SHA" "$CANDIDATE_SHA"
```

- [提取器](../../voglander-web/src/test/java/io/github/lunasaw/voglander/governance/ApiContractTest.java) 每次先删除旧候选，在 `voglander-web/target/api-contract.json` 输出本轮清单并调用 [差分器](../../scripts/governance/api/check.py)。单独运行 diff 只比较磁盘清单，不证明它属于本轮。检查前须清理过期的编译输出，尤其是本地删除、改名类后。干净 CI 不复用跨提交的 target。
- ADD 表示新路由，EXTEND 表示新增错误条目、事件声明或无默认、无校验的可选字符串和布尔查询参数或请求头。新增接口仍需审查路由覆盖、权限和消费者差异。其他新增绑定、字段变化、路由删除、已有错误码变化和异常处理声明变化以潜在破坏处理。装箱数字等可选参数也按保守策略复核。BLOCK 返回非零。REVIEW 表示静态信息不足，需核实行为，不可据此认定违规。
- 兼容新增先检查 diff，审阅通过后把本轮完整候选复制到 [基线](../../scripts/governance/api/baseline.json)。protect 从受信任基准提交读取旧快照，拒绝漏登记，修改后的快照必须与当轮重新提取逐字节一致，同时通过与旧清单的差分。首次引入门禁时基准中尚无此文件，按治理入口的首次安装检查处理。后续 CI 从受信任版本执行 protect。纯文档任务不传 --register，快照未动时不需要构建输出。差异无法静态认定时，补相同条件回放及消费者证据。已确认破坏性改变需单独决策和适配，脚本不接受跳过参数。
- [运行探针](../../voglander-web/src/test/java/io/github/lunasaw/voglander/governance/ApiRuntimeProbeTest.java) 校验状态、响应头、长度、原始响应字节 SHA-256 和关键调用，输出 `voglander-web/target/api-runtime.json`。受保护的[运行摘要](../../scripts/governance/api/runtime-digests.json) 不包含业务请求或响应样例。[双版本回放](../../scripts/governance/api/replay.py) 将两个 Git 版本分别解到临时目录，在 UTC 下使用同一测试、同一输入、同一摘要和独立 Maven 编译，只运行 replay，核实 XML 中恰好一个方法成功，比较两份输出。
- 私有交接文件可通过 `--handoff /private/path/to/record` 指定，沿用 FLOW-01 的 scenarios 数组，场景为 V51-ack-valid。读取 project、branch、endpoint、case、version、frontend、backend、sha256，核两份独立脱敏文件字节与摘要相同。仅支持确认请求有效整数 id 的回放，输入原始字节经 MockMvc 绑定并验证目标 id。交接来源和授权需人工复核。缺文件、缺场景、摘要不一致或两端引用同一文件时拒绝。未传入时明确报告这项未验证。

## 基线与测量

在提交 `75f4d6ee` 的独立 git archive 副本添加本轮测试及测试作用域 ASM 后提取。七个业务模块共发现 72 个 Spring MVC Controller，420 个方法与路径键，其中 GET 185、POST 166、PUT 35、DELETE 32、不限方法 2。含 226 个去重结构、68 个 ServiceExceptionEnum 条目和一组 AjaxResult 默认码。现有运行路由资源中的 34 项均已纳入。见[独立复核](review-api.md)。

- 使用 Spring 的组合映射和参数注解，按请求体、表单、路径、查询、请求头等区分，记录默认值、必填声明、消费和产生类型、条件启用、验证与序列化注解。Java 模块、Controller、签名只用于定位。按 Jackson 读写属性、JavaBean 可写属性、嵌套泛型、枚举和分页结构比较，按外部形状引用模型。17 项原始 AjaxResult 利用直接传给 success 的唯一局部变量补充推断，含 V22 分页。未从文档示例猜测未解析的结构。
- 静态声明含 SSE、二进制、文件上传、媒体入口。vision-detected 事件负载独立登记。拦截器、静态资源路径、权限字符串、候选状态、异常映射、GB28181 回调候选 24 个类另行记录。未发现显式项目 WebSocket 注册；新增已识别的 WebSocket、Servlet、消息映射或函数式路由会要求补充分类。第三方自动注册端点、动态注册、继承外部类的处理器、实际 GB28181/SIP/ONVIF/ZLM 报文、生成媒体 URL 和时序不能用此表证明。
- 84 个响应展开后仍含 dynamic，例如 Map、Object、原始泛型。自定义序列化器、运行时默认值、权限分支、响应流和副作用可能脱离签名变化。结构检查无法证明枚举实际编码、时间格式、空值、大小写、排序、错误文案、SSE 断开释放和历史数据兼容。授权与日志泄露需审查和行为测试。内联业务码只提取部分信号。
- [校准脚本](../../scripts/governance/api/check.py) 11 项通过，退出 0。含字段删除与类型变化、路由删除、可选绑定、默认值、全局异常映射、错误码、SSE、内部类型改名、基线登记后删除及同步篡改。登记测试用替身提供可信 Git 原文，不更改 Git。
- 运行探针覆盖 V22 空页、组合绑定与路径转换失败，V37 匿名、非管理员、默认分页及未找到，V38 节点未找到，V46 未登录、无授权和 Last-Event-ID 重连与 SSE 原始帧，V51 空请求体，V29 空字节拒绝。共 12 场景，其中 11 个使用真实 Spring MVC 分派、绑定、响应转换及局部异常处理，V29 直接调用核心。下游 Manager、授权数据源、JDBC 结果集隔离，未加载完整 JWT 过滤链，未连接真实数据库或外部设备。
- Apifox 只读核对 Voglander 主分支 V22、V37、V38、V46、V51 代表路径。未取得合规同版脱敏导出、双端摘要与交接记录，未写入线上项目。有效 JSON 请求与重复写入、V29 正常摘要和重复键、V51 确认状态回读、完整历史库与真实网络链路均未验证。存量脚本中的 JSON 不用作协议通过证据。

## 本轮退出码

|命令或临时副本实验|实测结果|
|---|---|
|上面的 Maven 选测，Corretto 17，依赖缓存就绪后离线运行|退出 0，3 项实跑，0 失败、错误、跳过，14.803 秒。两份当轮报告与登记清单分别用 cmp 核对，退出 0|
|上面的 Python selftest|退出 0，11/11|
|对临时清单副本调用 diff，原样或仅移动 Controller|均退出 0|
|分别删除路由、删除字段、修改字段类型、删除路径绑定、修改错误码、删除 SSE 负载、缺少候选文件|逐个退出 1|
|`python3 -B scripts/governance/api/replay.py 75f4d6ee HEAD`|退出 0。两个全新归档各执行 replay 一次，均 0 跳过，12 项观测一致。HEAD 与原版指向同一 SHA，验证了重复性。工作区测试另以相同生产源码执行，未证明两个不同业务版本间的兼容性|

初次缺少基线时提取测试失败，增加 V22 字节码推断及 V46 重连场景后旧校准文件亦被拒绝。正式登记仅使用原版生产源码的重新提取结果。跨版本脚本调试中测试类改名导致临时拷贝失败，已按最终名称重新完整执行上述命令。

## 菜单写入的单次契约迁移

[#287](https://github.com/lunasaw/voglander/issues/287) 的独立决策适用于 Apifox 6629203 主分支 6336767，版本 `vog-shared-9f67b0684a1cc6bc`。范围限于 `POST /system/menu` 与 `PUT /system/menu/{id}` 同时迁移。旧实现忽略状态并写入启用值。新请求支持可选整型 `status`，0 表示禁用，1 表示启用，省略时保持启用。原先写入流程依赖的 `meta` 和 `meta.title` 在绑定时显式校验。调用方应分别提交路由名 `name` 和显示标题 `meta.title`。越界状态和缺失标题会被拒绝，不执行写操作。

差分器将两条路由解引用并按键排序，使用 UTF-8 的紧凑 JSON 计算 SHA-256。只有已评审的旧、新摘要按顺序同时匹配，才将这两条路由的请求体变更逐项列为 EXTEND。完整登记和受信任基准比较照常执行。只改一个入口、反向变更、增删其他字段、改类型、放宽取值范围、改响应均不符合该决定。登记后旧摘要不再匹配。后续新增声明仍需独立评审。

## 协议实验室路由的单次退役决策

内置协议实验室（Protocol Lab）由独立的 `lunasaw/device-simulator` 承接，经 API-01 显式决策批准退役，对应 Apifox `6629203` 主分支 `6336767` 共享契约 `vog-shared-2bb23d7e933bc2a1`（41 条专属路由标为 `deprecated`，保留历史定义与回放证据）。范围严格限定为以下 41 条路由的原子性一次性退役：17 条 `/api/v1/lab/client/**`、21 条 `/api/v1/onvif/lab/**` 与 3 条 `/business-settings/protocol-lab*`。

差分器对退役前的 41 条完整解引用路由按 UTF-8 紧凑 JSON 计算 SHA-256（`7d26d9e34f4c03f576be9c76085881a05300ec13c5ff8866ceca68f8d8dae802`）。仅当旧基线精确匹配该摘要且候选清单同时移除全部 41 条路由时，才将其标为 EXTEND 并要求同步登记完整 `baseline.json`。任何部分移除、夹带移除生产路由或登记后再次删除路由均继续触发 BLOCK。

