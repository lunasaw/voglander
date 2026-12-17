# 旧 Java 客户端适配

已编译的旧调用方需要直接替换 JAR 时，参见[直接换包构建和验收](direct/README.md)。下文仅适用于需要显式隔离的宿主。

适用版本为按 90ab8c36 编译的本地受信 Java 调用端。宿主显式启用，生产服务和直接调用当前 Spring Bean 的代码沿用原构建。旧 Java 字节码通过独立类加载器取得旧类型。当前实现覆盖设备、通道、设备配置、媒体节点、用户五个 Manager，设备、媒体节点和设备地图三个 Controller，以及构造器引用旧 Manager 的 GbTalkService。

## 加载方式

1. 用 JDK 17 在仓库根目录运行 `bash compatibility/java-legacy/build.sh "$APP_CP" "$NEW_DIR"`。APP_CP 提供本次构建的七个模块和依赖的展开类路径，NEW_DIR 为不存在的目录。两份产物只包含适配类。
2. 将 `legacy-host.jar` 和当前应用类放在**同一个应用类加载器**里。宿主按当前 Spring 容器取得七个实际 Bean，按下例绑定。旧客户端和 `legacy-facade.jar` 均留在应用类路径外。仅使用宿主控制、已核验的本地 JAR。不要在 Web 接口、配置请求或插件上传逻辑中暴露路径或类名。
3. 生命周期覆盖旧客户端的全部调用，退出时先停止其工作线程，按相反顺序关闭两个加载器。每个宿主独立创建作用域。只有九个适配类型由作用域优先解析。DO、DTO、请求和返回类型与应用共享。客户端入口可由宿主自有的共享接口驱动。

```java
var bindings = new LegacyScope.Bindings(devices, nodes, channels, config, users, deviceWeb, nodeWeb);
try (var scope = new LegacyScope(facadeJar, bindings);
     var client = new URLClassLoader(new URL[] {clientJar.toUri().toURL()}, scope)) {
    Runnable entry = client.loadClass(trustedEntry).asSubclass(Runnable.class)
        .getConstructor().newInstance();
    entry.run();
}
```

不要将两版同名类一起放入普通类路径、Spring 扫描路径或 Boot 包。宿主与客户端交换参数时，不能跨作用域传递这九种同名类型。原方法经可访问的父类转发。直接反射 `getDeclaredMethod`、框架扫描、跨加载器强制类型转换、注入旧 Bean、混合版本调用和旧 Store 类不在本适配范围内。调用 Controller 仅用于原有受信 Java 调用，不增加 HTTP 映射。媒体节点删除沿用已批准的有效条件检查，空条件不会删除数据。旧 Wrapper 仅限原有受信 Java 查询。

## 复验要求

先用旧制品及依赖单独编译 `test/PreviousClient.java`，记录类文件 SHA-256，后续使用同一字节码。用当前应用的测试类路径和 host JAR 单独编译 `test/LegacyIntegration.java`。测试只允许使用独占回环 Redis 和新建的隔离 SQLite 文件。为独立 JVM 设置测试数据源、Redis 端口和测试所需的 Mockito 代理，运行 LegacyIntegration，依次传入 facade JAR、旧客户端目录、与测试主库 URL 相同的 SQLite 绝对路径。目录另有原版 LegacyClient.class 时可加第四个参数触发历史九项链接检查。只有进程退出 0、见到 LEGACY_OK、旧摘要复核一致且逐项回读符合预期，才接受该次测试。

旧客户端依赖其他公开类型或其入口直接交换旧 Bean 时，需先核对其常量池、构造器签名和调用链。默认替换应用 JAR 仍存在签名冲突，不能据此宣布所有插件二进制兼容。
