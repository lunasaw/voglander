# API-01 独立复审

由数据门禁实施者交叉检查 [API 提取器](../../voglander-web/src/test/java/io/github/lunasaw/voglander/governance/ApiContractTest.java)、[调用信号](../../voglander-web/src/test/java/io/github/lunasaw/voglander/governance/ContractSignals.java) 与[差分器](../../scripts/governance/api/check.py)。复审未修改 API 实现。问题交 API 作者修正后独立重放。测试在 `75f4d6ee` 的隔离构建副本和内存契约元数据中进行，没有新建业务 JSON 样例。

## 实际结果

|输入|初查|复测|
|---|---|---|
|普通 `@RestController` 的 GET 与自定义注解组合 `@Controller`、`@ResponseBody` 的 GET|两者 Spring MockMvc 均返回 200，第二个端点的扫描标志为 false|两者扫描标志均为 true，真实 MVC 响应仍为 200|
|`@RequestParam(required=false) int n`，旧请求不带该参数|真实 Spring MVC 抛出 IllegalStateException，差分误报 EXTEND|原始类型缺参仍报错，差分改判 BLOCK。无校验、无默认值的可选字符串仍为 EXTEND|
|嵌套 required 从布尔 false 变为数字 0|变更未检出|BLOCK，定位到 required|
|删除全局异常处理声明|只有 REVIEW|BLOCK，同时保留按类提示|
|仅移动 Controller，保持同一契约|无变化|无变化|
|删除既有路径、修改 produces|分别 BLOCK|分别 BLOCK|
|新增接口不登记，在下一次迭代删除|若快照冻结，两次比较分别为 ADD 和无变化|启用 `protect <base-sha> --register` 后，漏登记被拒，同步登记返回 0，删除返回 1，删除且同步更新快照仍返回 1|

## 方法与限制

- 使用独立构建的 Surefire 类路径，在临时目录以 `javac -parameters` 编译三个最小 Controller 和当轮提取器。分别用 `standaloneSetup` 发起无参数 GET，比较方法绑定元数据与实际状态或异常。复测命令退出 0。只证明受控的 Spring MVC 行为，不含真实 JWT 拦截器和外部系统。
- Python 复测复制已提取的元数据，只修改表列所示一项。登记场景在临时目录隔离基线与候选文件，用测试替身提供受信 Git 内容，调用实际 `protect`。没有提交 Git，未在 GitHub 执行工作流。仓库可重复运行 `python3 -B scripts/governance/api/check.py selftest`，本轮复审时 10 项通过，退出 0。
- 对照 [存量 HTTP 场景清单](../../voglander-web/src/test/resources/runtime-routes-v1.json)，34 个方法及路径键均出现在静态清单。复审时清单含 72 个 Controller 的 420 个路由键，展开 schema 后 84 个响应含 dynamic。静态结构无法证明动态值、实际错误和权限分支。拦截器路径和调用信号变化仍需独立审查。装箱 Integer 等可选参数按保守策略复核。全量运行时契约、Apifox 双端摘要及完整历史数据行为不能据此放行。
