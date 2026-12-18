# 数据访问、迁移与一致性

[开发索引](README.md) · 基线 `75f4d6ee`。下列门禁为第三阶段设计。每组按规则编号、文件、成员、违规调用及原因记录基线，仅允许原位置原行为存量，迁移或扩大调用重新检查。失败消息附位置和修复建议。涉及外部可见变化先固定旧契约并单独决策。

## ORM-01 持久化边界

适用所有生产模块，关联 V14、V15、V17、V19、V20、V22、V23、V26–V28、V36、V39、V40、V45、V52–V55。

- **MUST** 将表映射 DO、Mapper、SQL、复杂联表投影与方言实现放在 Repository。沿用 [DeviceMapper](../../voglander-repository/src/main/java/io/github/lunasaw/voglander/repository/mapper/DeviceMapper.java) 与 [DeviceService](../../voglander-manager/src/main/java/io/github/lunasaw/voglander/manager/service/DeviceService.java) 的分工。后者实际在 Manager 模块的 `manager.service`，是 MyBatis-Plus `IService<DeviceDO>` 单表能力，仅在持久化边界内使用。新增单表操作 SHOULD 复用 BaseMapper 和已有实现，避免复制 CRUD。
- **MUST NOT** 在 Web、领域 Service 或协议适配器直接使用 DO、Mapper、IService、Wrapper、连接或 JDBC 执行业务读写。配置注入只装配依赖，不能内联查询。Manager 内 MAY 构造类型安全的单表条件，不能维护 DDL 或拼装 SQL。
- **MUST** 从空 LambdaWrapper 开始，用明确的 condition 和字段引用构造动态条件。例如 [DeviceManager](../../voglander-manager/src/main/java/io/github/lunasaw/voglander/manager/manager/DeviceManager.java#L479) 的 `eq(query.getId() != null, DeviceDO::getId, query.getId())`。禁止 `new LambdaQueryWrapper<>(entity)` 隐式带入默认值。新增分页显式校验页码、大小，排序用稳定唯一键打破同值。存量保留原默认值、拒绝语义、同值排序行为、分页成员和总数，不得借重构改变页内记录。批量按方言参数上限分块，先批查关联键再组装，避免 V15 每行查角色。
- **MAY** 在联表、原子条件更新、批写或驱动差异无法用现有接口清晰表达时使用 Repository 自定义 Mapper SQL 或专用 JdbcTemplate Store。值参数绑定，动态列和排序用固定白名单，注明为何不用现有能力，验证三方言空值、时间边界和受影响行数。V20 仅目标唯一约束命中才可归类为重复，不能把 SQLite 19 全部归为同一业务错误。旧错误响应先在适配层保留。

**门禁** 每次 PR 对生产类型、调用和 Wrapper 构造器做增量依赖检查，解析实际接口继承，不能只匹配 Service 后缀。提示“ORM-01 越层读写，请经 Manager 并将 SQL 放入 Repository”。以下 13 处作为迁移候选，2 处装配只跟踪消费端，4 处仓储按方法审查。新增 SQL 随关联测试验证过滤、注入值、空集、分页边界、批量查询次数和方言结果。

### 生产源码 JdbcTemplate 清单

按引用文件去重，分类仅限 JDBC 职责，仓储归属合理不代表全部方法合规。

|文件|模块|判定|边界或治理方向|
|---|---|---|---|
|[RegionalMediaRepository](../../voglander-repository/src/main/java/io/github/lunasaw/voglander/repository/cluster/RegionalMediaRepository.java) 和 [SqliteRegionalMediaSchemaMigrator](../../voglander-repository/src/main/java/io/github/lunasaw/voglander/repository/config/SqliteRegionalMediaSchemaMigrator.java)|repository|已迁移|V17 原条件 SQL 和增量建表。策略编码仍保留原两处入口|
|[BizTaskMapper](../../voglander-repository/src/main/resources/mapper/BizTaskMapper.xml)|repository|已迁移|V09 由 BizTaskManager 在每项事务内按父状态、执行状态和计数更新|
|[ImageCollectionRegionBindingStore](../../voglander-repository/src/main/java/io/github/lunasaw/voglander/repository/image/ImageCollectionRegionBindingStore.java)|repository|已迁移|V26 由 ImageCollectionRegionBindingManager 提供版本读取和条件替换。目录身份和历史回退留在领域 Service|
|[DevicePositionQueryStore](../../voglander-repository/src/main/java/io/github/lunasaw/voglander/repository/device/DevicePositionQueryStore.java)|repository|已迁移|V23、V27 固定查询和时间读取。DevicePositionQueryManager 分别处理地图与视觉选点|
|[OnvifCredentialStore](../../voglander-repository/src/main/java/io/github/lunasaw/voglander/repository/onvif/OnvifCredentialStore.java)|repository|已迁移|V39 OnvifCredentialManager 负责信任替换事务，Web 保留原有校验与错误映射|
|[OnvifDeviceStore](../../voglander-repository/src/main/java/io/github/lunasaw/voglander/repository/onvif/OnvifDeviceStore.java)|repository|已迁移|V19 由 OnvifDeviceManager 统一事务，提交后复用设备失效逻辑。V20 的错误分类按独立审批实施|
|[RuntimeSettingsStore](../../voglander-repository/src/main/java/io/github/lunasaw/voglander/repository/runtime/RuntimeSettingsStore.java)|repository|已迁移|V45 由 RuntimeSettingsManager 暴露两类站点开关与版本条件写入|
|[OnvifNetworkSettingsStore](../../voglander-repository/src/main/java/io/github/lunasaw/voglander/repository/onvif/OnvifNetworkSettingsStore.java)|repository|已迁移|V53 网络配置通过 Manager 区分版本冲突和存储失败|
|[StartupOfflineDeviceStore](../../voglander-repository/src/main/java/io/github/lunasaw/voglander/repository/bootstrap/StartupOfflineDeviceStore.java)|repository|已迁移|V55 初始化器仅在显式启用后调用 StartupOfflineDeviceManager，按库存和位置分别写标记并执行对应事务|
|[VisionPluginVersionStore](../../voglander-repository/src/main/java/io/github/lunasaw/voglander/repository/vision/VisionPluginVersionStore.java)|repository|已迁移|V54 版本登记由 VisionPluginVersionManager 核对申请及修订，保留冲突后回读|
|[VisionPluginIntakeStore](../../voglander-repository/src/main/java/io/github/lunasaw/voglander/repository/vision/VisionPluginIntakeStore.java)|repository|已迁移|V40 由 VisionPluginIntakeManager 处理站点配额、票据和条件状态更新。文件失败仅补偿接收中的票据|
|[ManagedCascadeAttemptController](../../voglander-web/src/main/java/io/github/lunasaw/voglander/web/api/cascade/ManagedCascadeAttemptController.java)|web|越层|V52 对端事实交 Manager 维护|
|[BusinessTaskRuntimeConfiguration](../../voglander-service/src/main/java/io/github/lunasaw/voglander/service/task/BusinessTaskRuntimeConfiguration.java)|service|装配|构造取消协调器，随 V09 换为 Manager 依赖|
|[VisionEventStore](../../voglander-repository/src/main/java/io/github/lunasaw/voglander/repository/vision/VisionEventStore.java)|repository|合理仓储|按任务及执行批次存取事件，核对 complete 原子性|
|[TianyanStore](../../voglander-repository/src/main/java/io/github/lunasaw/voglander/repository/tianyan/TianyanStore.java)|repository|合理仓储|事件与 Feed 存储，核对序号并发|
|[ImageCollectionRegionDispatchStore](../../voglander-repository/src/main/java/io/github/lunasaw/voglander/repository/image/ImageCollectionRegionDispatchStore.java)|repository|合理仓储|调度评估和关联查询，核对并发领取|
|[ImageCollectionRegionRuleStore](../../voglander-repository/src/main/java/io/github/lunasaw/voglander/repository/image/ImageCollectionRegionRuleStore.java)|repository|合理仓储|按 owner 和幂等键查规则，核对唯一约束|

## DB-01 初始化、升级与数据保留

适用 Repository 启动初始化及所有数据库发布，关联 V01–V03、V17、V55。

**V01 独立 P0 发布阻断。** 原版（75f4d6ee）以缺少 `tb_cascade_channel` 触发全量重建。当前 [SqliteSchemaInitializer](../../voglander-repository/src/main/java/io/github/lunasaw/voglander/repository/config/SqliteSchemaInitializer.java) 只允许在同一事务内确认空库后运行[含 DROP 的全量脚本](../../sql/voglander-sqlite.sql#L12)。已有对象的库须先按[打包结构](../../voglander-repository/src/main/java/io/github/lunasaw/voglander/repository/config/SqliteSchemaContract.java)核对。无法识别或结构不符时拒启，保留原文件，在副本验证备份与恢复，禁止用旧版本重试损坏库。在排除非空库进入重建路径且保留数据回归通过前，阻断受影响的 SQLite 发布和升级。

1. **MUST** 先只读识别方言、业务对象、版本及必需表、列、索引、约束。确认空库才执行对应初始脚本。非空缺表、总表数够但结构不全、版本未知均不得推断为空库。可识别版本走增量，无法识别时停止并给出差异。
2. **MUST** 对齐[三方言增量目录](../../sql/migration/)与[早期脚本](../../sql/migrations/)，保留历史版本顺序。SQLite 按启动迁移链验证，MySQL、PostgreSQL 按部署步骤预执行并核对。记录脚本摘要、版本、备份和恢复点，重复执行按实际结构校验后跳过已完成步骤。失败停写，支持事务的步骤回滚，遇到隐式提交先核对残留，再从验证过的备份恢复或执行已审查的修复脚本，校验通过才续跑。
3. **MUST NOT** 在业务代码建表或未经授权重建。仅确认空库允许初始化，演练使用隔离副本。正确场景是旧库保留用户、设备、关联键并只补缺失对象，反例是 V03 只验证表出现。

**门禁** 涉及初始化、迁移、脚本打包的 PR 静态核对脚本来源和危险 DDL，发布前在隔离副本运行 [SqliteSchemaInitializerTest](../../voglander-web/src/test/java/io/github/lunasaw/voglander/repository/config/SqliteSchemaInitializerTest.java) 相关场景及受影响方言验证。覆盖真空库、缺哨兵且有数据、伪足量表、正常升级、重复升级、注入中途失败和恢复重启。逐行比对主键、业务字段、关联及预期转换，不能只数行。提示“DB-01 存量保护未证明，停止重建并补迁移和恢复证据”。V01 单独关闭，不能纳入新增违规豁免。

## MGR-01 Manager 模板与模型边界

适用 Manager 生产入口及其调用者，关联 V14、V16、V19、V22、V34、V35、V36、V38。

- **MUST** 简单 CRUD 必须经过 Manager 业务入口。Web 可经 WebAssembler 转换后直调，不强制增加转发层。复杂流程由领域 Service 跨 Manager 编排。Manager 校验业务键、状态及对象关系，调用已有 Assembler 转 DO，经单表能力或专用仓储写入，处理缓存，再返回 DTO、分页 DTO、ID 或明确操作结果。读取方向相反，Web 负责 VO。**MUST NOT** 让 DO、Mapper、Wrapper 或包含它们的集合、泛型、回调穿过 Manager 业务边界。
- **SHOULD** 先复用同域 add、updateById、get、deleteOne、deleteBatch、getPage 的模板流程，按实际方法签名扩展。[DeviceManager](../../voglander-manager/src/main/java/io/github/lunasaw/voglander/manager/manager/DeviceManager.java#L123) 的 add 展示校验与转换，getPage(DeviceQueryDTO, int, int) 展示条件和分页映射。这里是类内方法模板，不要求新增统一父类。不得照搬该类旧 DO 重载或 V34 废弃转换。唯一性预查用于提示，仍由数据库约束兜底。
- **MAY** 为状态机或同库多对象不变量设置专用 Manager 方法，复用校验、缓存和事务机制。已有对外 DO 形状通过兼容适配保留，替换前先比较实际响应。

**门禁** 每次 PR 扫描 Manager 公共业务方法完整泛型及上层调用，区分内部持久化接口和 DTO 门面。提示“MGR-01 暴露持久化类型，改用 DTO/QO 和 Assembler”。旧重载按调用点缩减。关联集成测试以真实持久化验证正常、重复拒绝、目标不存在、更新前后双键和分页回读。

## LOCK-01 缓存与分布式锁

适用缓存代理、Redis 及所有锁调用者，关联 V04、V05、V16、V18、V19、V41、V49、V59。

- **MUST** 数据库事实由持久化入口维护，Manager 负责变更失效。Redis 缓存可重建，不能替代提交结果。复用 CacheConstant 或同域常量，键按业务、作用域、主键或唯一键分隔，契约已有键保持兼容。读取经受代理的 Bean，禁止同类自调用绕过缓存。事务成功后失效主键、旧新业务键及受影响集合，回滚不发布新值。无事务仅在确认写入成功后处理。失效失败需可追踪重试与过期兜底，V41 需实测领取后崩溃再判定。
- **MUST** 用 [RedisLockUtil](../../voglander-repository/src/main/java/io/github/lunasaw/voglander/repository/cache/redis/RedisLockUtil.java#L82) 的显式所有者路径，generateLockValue 每次独立生成，分别设置租期和等待上限。仅获取成功才能进入临界区。中断恢复标志并退出，取消后停止重试。释放使用 [unLock(key, value)](../../voglander-repository/src/main/java/io/github/lunasaw/voglander/repository/cache/redis/RedisLockUtil.java#L153) 的 Lua 原子比较删除。**MUST NOT** 使用单键 unLock、批量无条件删键、失败后 finally 删锁，或复制 V18、V49 的第二套工具。租期不能覆盖工作时，需以数据库版本条件防过期持有者写入。
- 正例限定在 [DeviceChannelManager](../../voglander-manager/src/main/java/io/github/lunasaw/voglander/manager/manager/DeviceChannelManager.java#L977) 的 batchUpsertWithStatus 启用目录状态分支。外层同步中同键复用，CatalogLock.afterCompletion 在提交或回滚后释放。无外层时内部事务结束后 finally 释放。[writeCatalog](../../voglander-manager/src/main/java/io/github/lunasaw/voglander/manager/manager/DeviceChannelManager.java#L1079) 通过 afterCommit 清设备缓存。锁竞争返回 0 只适合允许丢弃的目录批次，不能照搬到用户修改。

**门禁** PR 扫描无令牌释放、直接删锁及新增锁工具，提示“LOCK-01 使用持有者令牌并延迟到事务完成”。真实隔离 Redis 加事务屏障测试 A 持有、B 超时、中断、过期易主、旧令牌释放失败、回滚和提交时序，预热后跨 Bean 回读双键。旧调用按风险逐处迁移，V41 单列崩溃探针，跳过不算通过。

## TX-01 一致性与破坏性操作

适用 Manager 写入口、任务完成参与者、领域编排及仓储条件 SQL，关联 V05–V09、V12、V13、V19、V28、V47、V59。

- **MUST** 同库跨表不变量由一个 Manager 事务维护，默认 REQUIRED 加入已有事务，使用代理入口或 TransactionTemplate，声明受检异常回滚策略。失败抛出或标记回滚，不能吞错后提交。独立事务只用于允许独立提交的事实，审查时证明主事务回滚后仍成立。任务同库完成参与者 MAY 在内核完成事务内幂等写入。
- **MUST** 以业务幂等键和原状态或版本做条件更新，核对受影响行数，重复请求回读既有结果。V47 按 ID 修改必须传递并核对目标 ID。删除先校验授权范围和支持字段，拒绝空条件、仅未知条件、空批次及丢失目标，去重限量，明确全回滚或逐项结果。禁止 V06 忽略过滤字段后扩大删除。会改变旧接口结果的保护措施单列待决。
- **MUST** 网络、文件、媒体动作在数据库事务外执行，持久化意图后发起，按远端确认或回读收敛，未知结果保留可重试记录和幂等补偿。V07、V08 不可把配置写入等同远端完成。V12、V13 先复现。V59 的 [目录快照](../../voglander-manager/src/main/java/io/github/lunasaw/voglander/manager/manager/DeviceChannelManager.java#L1032) MAY 在写事务前读取，限同设备串行、有条件写入及冲突兜底，不适用于依赖快照绝对新鲜的扣减。

**门禁** PR 检查无条件删除及事务内外部调用候选，人工确认传播与补偿边界，提示“TX-01 缺目标或失败收敛，请补条件写入、回读与补偿”。按变更在真实隔离库注入第二表失败、并发重复、空筛选、批次中断，外部适配器模拟超时及重复确认，核对无旁路删除、状态和缓存。历史问题先锁定旧响应，再分别治理内部事实与待批准的外部语义。
