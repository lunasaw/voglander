# 编译后分层检查独立复核

复核人在独立临时目录用 JDK 17 的 javac 编译实际 Spring、MyBatis、Jackson 类型的测试夹具，调用与门禁相同的 ASM ClassReader 和 BoundaryScan。未运行夹具中的 SQL。基准生产源码为 `75f4d6ee`，未修改工作区业务代码。

|真实编译用例|修正前|修正后|
|---|---|---|
|普通 GetMapping 返回 DeviceDO|WEB-01|WEB-01|
|方法注解 Exposed 组合 RequestMapping，返回 DeviceDO|漏检|WEB-01|
|GetMapping 返回 Object，未访问持久层|无结构命中|无结构命中|
|JdbcTemplate.update|ORM-01|ORM-01|
|JdbcClient.sql 后调用 update|漏检|ORM-01|
|SqlSession.delete|漏检|ORM-01|
|JsonMapper.builder().build()|漏检|MODEL-01|

初次独立运行编译和扫描退出 0，得到 2 个命中，遗漏的 4 项已交实现者修正。复核人重新复制修正后的 BoundaryScan 编译，退出 0，得到预期 6 个命中。已将相关场景并入 [BoundaryArchitectureTest](../../voglander-web/src/test/java/io/github/lunasaw/voglander/architecture/BoundaryArchitectureTest.java)，可在仓库根执行 `mvn -pl voglander-web -am -Dtest=BoundaryArchitectureTest -Dsurefire.failIfNoSpecifiedTests=false test`。

审查时 [debt.json](../../scripts/governance/architecture/debt.json) 有 226 个唯一指纹，V19 对应 OnvifRegistry 的 12 个指纹。抽查 P3-01 至 P3-04 的类型及成员归属。记录的调用事实不能证明运行时已造成数据损坏或锁所有权丢失。动态反射、运行时代理分派、调用者看不见的外部库实现仍需行为验证。Object 返回类型无法单凭签名证明没有持久化实体。
