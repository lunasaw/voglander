# shared-maven：共享 JDK 17 / Maven 构建入口

LUNA-11 级联和 LUNA-10 SIP 共用这一个入口。两边用同一个固定镜像、同一份 Maven 下载缓存，每个工作区有自己的源码、`target/`、临时目录和私有本地仓库。

## 入口命令

```bash
/Users/weidian/voglander-env-lab/shared-maven/bin/mvn-shared <info|warm|run|clean|help>
```

## 版本约定

| 项 | 值 |
|---|---|
| 镜像 | `docker.m.daocloud.io/library/maven:3.9.11-eclipse-temurin-17@sha256:e4a7ace3dc0d645ed97f8d9ad0b0d3f0b14fa8d150138f27f116d7105a639b82` |
| Maven / JDK | 3.9.11 / Temurin 17.0.17+10，linux aarch64 |
| settings | 宿主 `~/.m2/settings.xml`，只读挂载到 `/etc/mvn/settings.xml`，文件不修改、不输出 |
| 编译级别 | 命令行固定 `-Dmaven.compiler.source=17 -Dmaven.compiler.target=17`（见“已知坑”） |

镜像按摘要引用，所以有人重新推送同一个 tag 也不会改变构建底座。

## 目录约定

```
shared-maven/
  bin/mvn-shared          入口脚本
  cache/m2repo            共享下载缓存，只有 warm 写入
  cache/.warm-ok          最近一次成功预热的记录（时间、来源、HEAD、大小）
  cache/.warm.lock/       预热写锁（mkdir 原子锁，记录持有者 pid）
  src/<name>              只读复制来的候选源码（不在其他 Agent 的目录里构建）
  work/<name>/src         工作区源码副本，target/ 在这里
  work/<name>/m2repo      工作区私有本地仓库，mvn install 只会写到这里
  work/<name>/tmp         容器 HOME、TMPDIR、java.io.tmpdir
  logs/<name>-<UTC>.log   每次运行的完整日志，最后一行是 exit_code 和耗时
```

## 并发与隔离模型

- **共享缓存只有一个写者。** 只有 `warm` 会挂载 `cache/m2repo`，而且要先拿到 `cache/.warm.lock`。第二个 `warm` 会等待；如果持有锁的 pid 已经退出，过期的锁会被回收。普通 bind mount 本身不带任何锁，所以锁由脚本负责。
- **`run` 从不挂载共享缓存。** 每个工作区第一次使用时，用 APFS 写时复制（`cp -c`）把缓存克隆到 `work/<name>/m2repo`。克隆几乎不占额外磁盘，两个工作区之间也不会互相写。之后共享缓存重新预热过（`.warm-ok` 比工作区的种子标记新），下一次 `run` 会增量补克隆，工作区自己已经 install 的产物会保留。
- **自建 SNAPSHOT 不会进共享缓存。** `mvn install` 只写工作区私有仓库。所以同版本号（`1.0.2-SNAPSHOT`）的不同分支互相看不到对方的产物。
- 这里不使用 BuildKit：构建跑在 `docker run` 容器里，不是 `docker build`。所以 `sharing=locked` 不适用，写缓存的互斥由上面的写锁保证。

## 级联（LUNA-11）调用示例

```bash
E=/Users/weidian/voglander-env-lab/shared-maven/bin/mvn-shared

# 1. 只读复制固定候选（不碰 LUNA-11 正在使用的目录）
mkdir -p /Users/weidian/voglander-env-lab/shared-maven/src && cd "$_"
git init -q luna11-pr159 && cd luna11-pr159
git remote add origin https://github.com/lunasaw/voglander.git
git fetch --depth 1 origin pull/159/head && git checkout -q FETCH_HEAD
git rev-parse HEAD   # 预期 495e5bb2decf63a4670e248912c202a2f1f21970

# 2. 预热（会真实执行一次目标用例，把 surefire 的 JUnit provider 也拉进缓存）
$E warm --source ./src/luna11-pr159 -- \
  -pl voglander-repository -am -DskipTests=false \
  -Dtest=CascadeInviteTicketStoreTest -Dsurefire.failIfNoSpecifiedTests=false

# 3. 定向回归：真实 SQLite + 票据消费，离线运行
$E run --workspace luna11-a --source ./src/luna11-pr159 --offline -- \
  -pl voglander-repository -am \
  -Dtest=CascadeInviteTicketStoreTest -Dsurefire.failIfNoSpecifiedTests=false test
```

Dot 拿到最终候选后，换一个工作区名复跑，不会影响已有工作区：

```bash
$E run --workspace dot-final --source <最终候选目录> --sync -- <同样的 Maven 参数>
```

要加跑 `voglander-web` 下的级联用例，先用 `-pl voglander-web -am` 再预热一次（`voglander-web` 依赖更多，暂未预热，见“未确认项”）。

## SIP（LUNA-10 / LUNA-13）调用示例

LUNA-13 维护的 SDK 描述文件是 `sip-acceptance/prepare/pom-sdk.xml`（Sip-Proxy `gb28181-server:1.8.10`）。这里只复制，不修改它：

```bash
E=/Users/weidian/voglander-env-lab/shared-maven/bin/mvn-shared
mkdir -p /Users/weidian/voglander-env-lab/shared-maven/src/sip-sdk-probe
cp /Users/weidian/voglander-env-lab/sip-acceptance/prepare/pom-sdk.xml \
   /Users/weidian/voglander-env-lab/shared-maven/src/sip-sdk-probe/pom.xml

$E warm --workspace _warm-sip --source ./src/sip-sdk-probe -- dependency:resolve
$E run  --workspace sip-sdk   --source ./src/sip-sdk-probe --offline -- dependency:resolve
```

LUNA-13 怎样复用：SIP 专用层的 Java 依赖改为通过 `mvn-shared warm/run` 解析，不再另建 `~/.m2` 子目录或单独的 Maven 卷。Python 部分和固定 SDK 的选择仍由 LUNA-13 负责，本入口不涉及。
## 实测结果（2026-12-09，Mac mini，Docker 29.3.1）

| 场景 | 命令要点 | 退出码 | 耗时 |
|---|---|---|---|
| 冷预热，因 Nexus 连接超时失败 | `warm … test-compile` | 1 | 482.9s |
| 冷预热，因 settings 里的 jdk-1.8 profile 失败 | `warm` | 1 | 578.2s |
| 预热成功（依赖已在上一次下载） | `warm … test-compile` | 0 | 13.8s |
| 预热并执行目标用例 | `warm … -Dtest=CascadeInviteTicketStoreTest` | 0 | 35.4s |
| 工作区 A，离线，暖缓存 | `run luna11-a --offline … test` | 0 | 11.1s，Tests run: 2, Failures: 0 |
| 工作区 B，离线，首次克隆 | `run luna11-b --offline … test` | 0 | 17.6s，Tests run: 2, Failures: 0 |
| A、B 并发，离线 | 两个 `run` 同时执行 | 0 / 0 | 24.7s / 24.7s |
| A 私有 install（在线） | `run luna11-a … -DskipTests -Dgpg.skip=true install` | 0 | 33.0s |
| SIP SDK 预热 | `warm _warm-sip … dependency:resolve` | 0 | 6.7s（前两次因 Nexus 超时失败：124.6s、75.7s） |
| SIP SDK 离线解析 | `run sip-sdk --offline … dependency:resolve` | 0 | 7.1s |
| 写锁 | 第二个 warm 等待；持有者退出后回收过期锁 | 0 | 7.3s |

真正的冷下载在 `-U` 之前那几次失败里已经付过了。镜像吞吐约 266 KB/s（`spring-core` 1.9 MB 用了 7.4s），一次完整冷预热要好几分钟到十几分钟，主要取决于 Nexus 是否超时。

### 共用和隔离的证据

- **共用缓存**：A、B 和 SIP 工作区都用 `--offline` 跑通。离线模式下 Maven 不会联网，所以依赖只能来自共享缓存克隆出来的副本。
- **target 隔离**：在 A、B 的 `voglander-repository/target/` 各放一个哨兵文件，两边并发构建后，哨兵都还在，而且只出现在自己的工作区。
- **install 隔离**：A 执行 install 后，`work/luna11-a/m2repo` 里有 `voglander-repository-1.0.2-SNAPSHOT.jar`；共享缓存里 `io/github/lunasaw/voglander-*` 的数量是 0。
- **共享缓存未被 run 修改**：A 在线 install 前后，`cache/m2repo` 中比 `.warm-ok` 新的文件数都是 0。
- **全局配置未改**：`~/.m2/settings.xml` 的 mtime 仍是 2026-12-08 15:45:53，权限 `-rw-------`。没有修改全局 Docker 或 Maven 配置，没有碰 18080/18949，所有容器都以 `--rm` 运行，结束后没有残留。

## 已知坑和排查方法

| 现象 | 原因 | 处理 |
|---|---|---|
| `records are not supported in -source 8` | 宿主 settings 里有 `jdk-1.8` profile，`activeByDefault=true`，会把编译级别压到 1.8 | 入口在命令行固定 17。命令行属性优先于 profile 属性，所以 settings 文件不用改 |
| `Connect to nexus.vdian.net:80 … Connect timed out` | 内网 Nexus 偶发拒连 | 入口已设置 resolver 重试和超时；warm 带 `-U`，重新执行一次即可。Maven 3.9 会忽略 `maven.wagon.*` 属性 |
| `… has not been downloaded from it before`（离线） | 缓存里缺插件或 provider | 用同样的参数再 warm 一次。surefire 的 JUnit provider 只有真正执行测试时才会下载 |
| `bind source path does not exist: /host_mnt/…` | 目录刚删掉重建，Docker Desktop 的文件共享还没同步 | 源码同步已改为原地 `rsync --delete`；仍出现时等几秒重试 |
| 依赖 `1.0.2-SNAPSHOT` 的兄弟模块找不到 | 只用了 `-pl`，没有带上依赖模块 | 加 `-am` |
| warm 一直卡在 `waiting for warm lock` | 有另一个预热正在运行 | 看 `cache/.warm.lock/pid`。如果进程已经不存在，锁会自动回收 |

排查顺序：
1. `mvn-shared info`：查看镜像、缓存大小和最近一次预热记录。
2. `logs/<workspace>-<UTC>.log`：最后一行是 exit_code，用 `grep '^\[ERROR\]'` 定位错误。
3. `docker ps -a --filter name=luna14-mvn`：正常应该为空。

## 清理本任务资源

```bash
E=/Users/weidian/voglander-env-lab/shared-maven/bin/mvn-shared
$E clean --workspace luna11-a           # 删除单个工作区
$E clean --all                          # 删除所有工作区和日志，保留缓存
$E clean --all --cache                  # 再清空共享缓存
rm -rf /Users/weidian/voglander-env-lab/shared-maven   # 删除整个入口
```

本任务没有创建镜像、卷或常驻容器，不需要用 Docker 命令清理。

## 未确认项

- `voglander-web` 下的级联测试（`ManagedCascade*`、`Cascade*ControllerTest`）还没预热，也没跑。它们依赖完整 Spring 上下文，下载量大很多，按任务要求只做了小范围回归。
- 完全断网的冷启动没有验证（任务不要求断网）。离线证明只覆盖“暖缓存 + `-o`”。
- 最终候选需要由 Dot 独立复跑。这里只用固定基线 `495e5bb` 证明入口可用。
- Mac 上 Docker（linuxkit aarch64）的耗时不能代表生产 Linux 的性能。
