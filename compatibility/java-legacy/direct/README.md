# 旧 Java 字节码直接换包

适用于按 90ab8c36 编译的旧 Java 调用方。原调用类无须改写、重编译或接入专用类加载器。JDK 17 构建，构建期使用 ASM 和 ASM Tree 9.6。兼容包与普通包使用同一份业务代码及运行依赖。

## 生成

在项目根目录先按项目环境准备依赖，设置 ASM_CP 为上述两个构建工具 JAR 的类路径，OUT 为尚不存在的输出目录。构建产物如需签名，在组装后签名。

```sh
mvn -B -ntp '-P!ossrh' -pl voglander-web -am -DskipTests -Djacoco.skip=true package
python3 -B compatibility/java-legacy/direct/assemble.py --asm-classpath "$ASM_CP" "$OUT"
```

- 平铺类路径用 `modules/` 里的 manager 和 web 同时替换对应模块，保留同一版的其余模块和依赖。若宿主固定文件名，沿用其原文件名。每个类型只保留一份。不要加入 legacy-facade、旧应用模块或另一个版本的同名模块。
- 整体启动用 `boot/voglander.jar` 替换可执行包。它已内含上述替换。不要再向启动类路径添加模块包。
- `manifest.json` 列出普通输入、兼容输出和十个新增或改写类的 SHA-256。保留原包及部署清单，切换前核对摘要。应用回退应整套恢复原版本，涉及数据库时另按 [1.0.37 回退说明](../../../sql/migration/1.0.37-PUSH-PROXY-INSERT-TOKEN.md) 验证。

## 边界与验证

直接换包版恢复 26 处旧描述符或访问权限，以及一个泛型元素契约。JVM 允许用不同的返回描述符区分旧方法和当前方法。新增入口是供已编译代码调用的 public synthetic 方法或构造器，不作为新的源码重载、Spring 路由或 Java 泛型桥。旧入口调用现有 Bean 和业务路径。地图旧构造器经适配器建立现有的位置查询组件，Spring 使用有注解的当前构造器。

`UserManager.getUserMenus(Long)` 的两种泛型都擦除为 List。同一调用点无法识别外部期望的元素类型。旧客户端选兼容包，取得 MenuDO。调用该方法并读取 MenuDTO 的当前客户端选普通构建。两种外部调用方不可在一个类加载空间混用该方法。内部菜单路径在两种构建都走显式的 DTO 查询。构建前确认宿主的调用版本。需要源码重新编译或宿主隔离时，另查[隔离方案](../README.md)。

在临时目录编译校验工具。CURRENT_CP 只含待测发行包及其正常依赖，OLD_CP 是独立旧版参考类路径，TOOLS 是临时目录。参考类只用于读取旧签名。工具核对九类 145 个公开构造器和方法的 JVM 链接能力及泛型签名。

```sh
javac --release 17 -proc:none -d "$TOOLS" compatibility/java-legacy/direct/VerifyApi.java
java -cp "$TOOLS:$CURRENT_CP" VerifyApi "$OLD_CP"
```

发放前还应以未重新编译的实际调用方在平铺类路径和 Spring 代理上核对返回值、拒绝、事务及菜单元素类型。核对 Boot 包与模块包的类摘要、HTTP 契约和启动行为。仅能解析声明不足以证明行为兼容。
