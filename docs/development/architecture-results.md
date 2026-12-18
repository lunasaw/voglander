# 编译后架构门禁与校准记录

[门禁总表](gates.md) · [模块边界](../architecture/boundaries.md) · [数据规则](data-rules.md) · [接口与模型](api-rules.md) · [按方法选参考](references.md)

## 运行与判定

使用 JDK 17，在仓库根目录执行以下命令。跨模块需要 `-am`，在干净检出或清除过期编译产物后运行。只执行指定测试。

```sh
mvn -B -pl voglander-web -am -Dtest=BoundaryArchitectureTest -Dsurefire.failIfNoSpecifiedTests=false -Djacoco.skip=true test
```

[BoundaryArchitectureTest](../../voglander-web/src/test/java/io/github/lunasaw/voglander/architecture/BoundaryArchitectureTest.java) 枚举七个生产模块的 target/classes，交给 [BoundaryScan](../../voglander-web/src/test/java/io/github/lunasaw/voglander/architecture/BoundaryScan.java) 读取。只使用测试依赖 ASM Tree 9.6。它直接提供指令、签名、成员、注解和方法引用，未再引入 ArchUnit 构建第二份类型图。父 POM、测试与聚合模块的依赖由统一入口另查。测试缺失和跳过也须由统一入口对账，单看 Maven 返回值不足以放行。

扫描先输出 `voglander-web/target/architecture-scan.json`，只读比对 [精确债务清单](../../scripts/governance/architecture/debt.json)。每个指纹含规则、路径、所属类、方法描述符或字段、类型、目标和表达式摘要。表达式取不含行号和调试信息的指令前缀，遇到局部存储、跳转、返回、无返回值调用等边界重置。签名取泛型和嵌套引用路径。多次出现按同一指纹累加。编译器可能复制 finally，因此计数单位为指令位置，例如 V04 八个解锁点编译为十六次。排除 javac 自动生成的可序列化方法引用反序列化副本。

新增或扩大立即失败，已清退或数量下降也须在同一修改中删除相应条目或调低计数。读取报告定位旧指纹，核对调用方与契约后手动缩减，禁止把报告整体替换为清单。改名、迁移、修改表达式应复核。新候选先登记事实和适用规则，复核前不可作为豁免。编译器版本、字节码生成方式改变可能带来差异。方法内两个拥有相同目标、相同指令摘要和相同数量的等价位置不可区分，未做完整数据流分析。

## 实测范围

以 `75f4d6ee1cac6efaf27f58b8322c581a771a88ba` 的 git archive 在独立目录构建，仅覆盖测试代码、测试 POM 与清单。共 226 个指纹，235 次。表内数量为指纹数。

|规则|数量|阻断的事实及处理|
|---|---:|---|
|ARC-01|0|生产模块逆向继承、类型签名及指令引用。把入站接口移到下层，保留回调与 SPI|
|SVC-01|10|Service 持有单表接口，或直接调用实体、Wrapper、持久化接口。按 StreamProxyBizServiceImpl 等定位，改由 Manager 处理|
|ORM-01|145|仓储外 JdbcTemplate、JdbcOperations、NamedParameter、JdbcClient、SqlSession 及 JDBC 常见 SQL 方法，Web 等上层直接调用持久化类型，带实体构造条件。参照 DeviceManager 显式构造谓词，SQL 下沉|
|MGR-01|21|Manager 公开业务方法含 DO、Mapper、IService、Wrapper，含泛型及项目内嵌套字段。改为 DTO、QO，保留装配器内部转换|
|WEB-01|8|Spring 直接映射与项目内组合映射方法暴露持久化类型。V22 与 V38 先核对绑定再以 WebAssembler 转换|
|MODEL-01|33|Jackson、Gson 构造与常见编解码调用，DeviceChannelDTO 的 convertDO、convertDTO 及其方法引用。新代码复用 FastJSON2 和 DeviceChannelAssembler|
|LOCK-01|8|RedisLockUtil 单参数释放。核实令牌、事务完成时机并执行 Redis 竞争测试|
|SPI-01|1|对 MediaProtocolHandler 实现做 instanceof，回到 MediaProtocolRouter 判断能力|

未覆盖反射或动态注册、外部自定义组合映射注解、仅通过 getter 计算的嵌套模型、缺失字节码的外部继承链、非标准命名的 Manager、全部第三方或封装 SQL 及序列化入口。类型事实不能证明 SQL 实际结果、缓存、分片、事务、锁归属、序列化兼容或协议语义。移除源文件后残留的 class 可能污染本地增量结果，须在干净检出复核。

## 第三阶段新增候选与复核

首次扫描与 [V01–V61](audit-map.md) 逐类比对。以下编号单列，不改写历史审计原判。只登记核实后的结构事实，逐项位置与成员可按 audit 过滤债务清单。

|候选|数量|证据与结论|
|---|---:|---|
|P3-01|18|九个额外 Jackson 入口类，包括 AdministrativeRegionLookup、VisionClipEvidence、VisionPluginTasksController。核实目标为 ObjectMapper 构造、readTree、readValue、writeValueAsString 或 writeValueAsBytes，未将字段注解记为旁路|
|P3-02|16|PersistentVisionClipArchive、VisionClipEvidence、VisionPluginEventReader、VisionPluginRuntimeTask、VisionPluginTaskPlanning 直接使用 Connection.prepareStatement 或 PreparedStatement.executeQuery。19 个 JdbcTemplate 文件之外的 JDBC 调用|
|P3-03|48|UserInitializer、StreamProxyBizServiceImpl、DeptController、DeviceChannelController、DeviceController、RegionalMediaController、RoleController、UserController 持有或直接操作持久化类型。核实接口继承 IService、BaseMapper 或直接操作 DO、Wrapper。AuthService 未继承 IService，不按包名认定|
|P3-04|2|DeviceChannelManager 的 listDeviceChannelDTO、getDeviceChannelDTOByEntity 通过 QueryWrapper(Object) 带入实体。只记录隐式条件构造，未断定发生误删|

## 正反例

JDK 17、Maven 3.10.2。首次缺少基线执行返回 1。加入复核条目后上述命令复跑返回 0，Surefire 五方法实跑五个、失败零、跳过零。一次增量构建耗时 5.538 秒，测试耗时 1.923 秒，不代表冷启动耗时。

- 真实样本命中 V19 OnvifRegistry 12 个 JDBC 调用点，BusinessTaskRuntimeConfiguration、VisionTaskConfiguration 仅装配不命中，仓储内 Store 调用合法。V14 命中 UserManager.getUserByUsername，V22 命中 DeviceController.listPageByEntity，V29 三个及 V46 两个编解码位置入账。V30、V34、V36 命中具体类型判断、八处废弃转换与四处隐式实体构造。
- 独立编译夹具覆盖 Controller 调 Manager、DTO 分页、内部辅助方法、令牌锁、协议接口判断与空 Wrapper 正例。反例覆盖越层 IService、BaseMapper、JdbcTemplate 方法引用、重复调用、反向依赖、嵌套泛型持久化泄漏、额外 Jackson 构造、具体实现判断、无令牌解锁和隐式谓词。空扫描、指纹移位、已清项重入及数量变化均断言拒绝。
- 另在临时目录对 OnvifRegistry.delete 最后一条 update 做副本实验。用 Surefire 报告的 java.class.path 和 `javac -g -parameters -encoding UTF-8 -cp "$CP" -d voglander-web/target/classes "$TMP/OnvifRegistry.java"` 编译各变体，再执行上述 Maven 命令。仅加注释、空行和改缩进返回 0；复制同一句返回 1 并报告 count=2；删去该句返回 1 要求清退；只替换 SQL 表名返回 1 报新指纹；恢复原版返回 0。每次均实跑五个方法，负例各失败一个，全部零跳过。只读取编译结果，未执行变体中的数据库操作。
