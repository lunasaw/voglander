# 按方法选择参考实现

[专项索引](README.md) · [审计反例](audit-map.md)

先找同领域已有调用点，再沿表中方法检查前置条件。链接定位基线实现，复用范围止于所列行为。

|入口与规则|可复用的机制|限制与复验|
|---|---|---|
|[DeviceWebAssembler](../../voglander-web/src/main/java/io/github/lunasaw/voglander/web/api/device/assembler/DeviceWebAssembler.java#L152) · WEB-01|pageReqToQueryDto 将分页请求变成查询 DTO|仅适用于显式转换的字段。V22 旧路由须另验默认值和筛选|
|[DeviceAssembler](../../voglander-manager/src/main/java/io/github/lunasaw/voglander/manager/assembler/DeviceAssembler.java#L30) · MODEL-01|toDeviceDTO 与 toDeviceDO 分隔存储模型|不作为 Web 字段白名单。核对时间、空值和扩展字段|
|[DeviceManager](../../voglander-manager/src/main/java/io/github/lunasaw/voglander/manager/manager/DeviceManager.java#L472) · MGR-01 / ORM-01|getPage(DeviceQueryDTO, int, int) 显式条件和分页转换|仅参考条件和结果映射，不复制旧排序、方言 SQL 或 DO 签名|
|[DeviceChannelManager](../../voglander-manager/src/main/java/io/github/lunasaw/voglander/manager/manager/DeviceChannelManager.java#L977) · TX-01 / LOCK-01|batchUpsertWithStatus 的目录状态分支，CatalogLock.afterCompletion 解锁，writeCatalog 中 afterCommit 清设备缓存|三参 tryLock 的 10 是等待秒数，租期用默认值。外层同步存在时复用锁，否则内部事务结束后释放。V59 只涵盖快照与写入分离。V04 的单键释放、V34 的转换不得复制|
|[RedisLockUtil](../../voglander-repository/src/main/java/io/github/lunasaw/voglander/repository/cache/redis/RedisLockUtil.java#L82) · LOCK-01|四参 tryLock 分离租期与等待秒数，中断恢复标志。配合 generateLockValue 和双参 unLock 的 Lua 校验|单参释放不是安全范例。令牌防误删，不能保证租期内完成，另验过期易主和日志脱敏|
|[MediaProtocolRouter](../../voglander-service/src/main/java/io/github/lunasaw/voglander/service/live/protocol/MediaProtocolRouter.java#L38) · SPI-01|构造器收集 supportProtocols，拒绝重复并发布只读表，getHandler 按协议类型查找|未知或空协议可能返回 null。必须由调用者定义拒绝行为，不照搬异常兜底或按实现类选择回放|
|[ImageThumbnailService](../../voglander-service/src/main/java/io/github/lunasaw/voglander/service/image/ImageThumbnailService.java#L54) · ASYNC-01|固定工作线程、ArrayBlockingQueue 和 AbortPolicy。get 限时等待，超时取消，中断恢复，流自动关闭，close 请求停机|适用于可拒绝的短任务。shutdownNow 不保证已经退出，需额外验证终态。不能替代持久任务|
|[LongTaskHandler](../../voglander-client/src/main/java/io/github/lunasaw/voglander/client/service/task/LongTaskHandler.java#L1) · SVC-01|从 Client 契约接入领域执行，保持任务引擎与业务处理分离|不能把协议心跳变成业务任务。用既有内核验证重试、取消和恢复|
|[TaskContractDependencyArchitectureTest](../../voglander-web/src/test/java/io/github/lunasaw/voglander/architecture/TaskContractDependencyArchitectureTest.java#L27) · ARC-01|clientModuleDependsOnlyOnCommon 解析 POM，taskContractsContainNoUpwardOrDomainHandlerReferences 限定任务源码范围|文本扫描不覆盖动态加载与所有传递依赖，不能宣称九模块均受检|
|[TechnicalSchedulerArchitectureTest](../../voglander-web/src/test/java/io/github/lunasaw/voglander/architecture/TechnicalSchedulerArchitectureTest.java#L45) · ASYNC-01|scheduledComponentsMustBeExplicitlyClassifiedOutsideBusinessTaskScope 对照集合、注解及业务调度方法，另验 EnableScheduling|不证明运行时开关、互斥或关停，增加调度器先验证归属|
|[UniqueKeyFactory](../../voglander-web/src/test/java/io/github/lunasaw/voglander/support/UniqueKeyFactory.java#L26) · TEST-01|deviceId、serverId、callId 分别生成隔离键|仅供测试。异步及跨请求副作用仍须显式清理|
