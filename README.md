# shared-maven：共享 JDK 17 / Maven 构建入口

LUNA-11 级联和 LUNA-10 SIP 共用这一个入口：同一个固定镜像，同一套已发布的依赖缓存代（generation）。每个工作区有自己的源码、`target/`、临时目录和私有可写本地仓库。

## 入口命令

```bash
/Users/weidian/voglander-env-lab/shared-maven/bin/mvn-shared <info|warm|run|verify|rollback|clean|help>
```

## 版本约定

| 项 | 值 |
|---|---|
| 镜像 | `docker.m.daocloud.io/library/maven:3.9.11-eclipse-temurin-17@sha256:e4a7ace3dc0d645ed97f8d9ad0b0d3f0b14fa8d150138f27f116d7105a639b82` |
| Maven / JDK | 3.9.11 / Temurin 17.0.17+10，linux aarch64 |
| 上游 | 仅 Maven Central `https://repo1.maven.org/maven2`（`conf/settings-central.xml`，`mirrorOf=*`，无凭据） |
| 校验 | 所有 Maven 调用固定 `-C`（strict checksums，SHA-1） |
| 宿主 settings | 不读取、不挂载、不修改 |

## 缓存代模型

```
store/.writer.lock          flock(2) 写锁；内容是持有者记录（token、pid、role、时间）
store/staging/<id>/         正在构建的代，读者永远不会用到
store/generations/<id>/     已发布代，整棵树只读（文件 0444，目录 0555）
    repository/             Maven 本地仓库
    MANIFEST.tsv            每个文件的 sha256、大小、相对路径
    GENERATION.json         来源、镜像、上游、校验策略、清单摘要
store/current -> generations/<id>    rename(2) 原子切换
store/previous -> generations/<id>   上一代，用于回滚
work/<name>/m2repo          工作区私有可写副本（APFS 写时复制）
```

**写者（`warm`）**
1. 通过 `genstore lock-exec` 拿内核 `flock` 写锁后再 `exec` 成写者进程。锁的寿命等于写者进程树，进程被 `kill -9` 也由内核释放，所以没有“无主过期锁回收”。每个持有者有随机 token，`publish`/`rollback` 前后都检查 token 仍是自己的，并确认锁确实被持有。
2. 新建 `staging/<id>`。默认从空目录开始；`--from-current` 时先复制 `current`，并按清单核对副本。
3. 在 staging 上用 Central 和 `-C -U` 解析；Maven 非零退出即失败，staging 保留做证据，`current` 不动。
4. 日志里出现 `ChecksumFailure`、`Checksum validation`、带 checksum 的 WARNING、`Could not transfer` 或 `lastUpdated` 都拒绝发布。
5. `publish` 全量复核：每个构件必须有 `.sha1` 且摘要一致；`maven-metadata-*.xml` 若带 sidecar 也要核对；不允许 SNAPSHOT、`.lastUpdated`、`.part`、`.locks`、非普通文件。然后写清单、整棵树设为只读、按清单复核一次，再 `rename` 进 `generations/` 并原子切换 `current`，原来的 `current` 记为 `previous`。

**读者（`run`）**
- 只解析 `current` 指向的已发布代（元数据 `state=published`，清单摘要一致），从不挂载 store。
- 把该代克隆进 `work/<name>/m2repo`，按清单逐文件核对 sha256 和大小，通过后才启动 Maven。日志记录 `generation=<id>`。
- `mvn install` 只写私有副本，不会进入任何代。

## 离线 test 的预热边界

`warm` 默认带 `-DskipTests`，且没给目标时补 `test`。这样能拉到编译依赖、test 作用域依赖和 surefire 插件本身，但 surefire 只有真正执行测试时才按需解析 JUnit 平台的 provider（`org.apache.maven.surefire:surefire-junit-platform` 及其依赖的 `junit-platform-launcher`）。所以默认 warm 发布的代适合离线 `compile`/`dependency:resolve`；离线 `test` 会报 `surefire-junit-platform ... could not be resolved`。

要让某个项目能离线 `test`，预热时必须真跑一次该项目的测试：

```bash
$E warm [--from-current] --source <项目> -- <范围参数> -DskipTests=false test
```

provider 版本跟随项目里的 surefire 版本和 JUnit 版本，另一个项目用了不同版本就要对它再预热一次；`--from-current` 可在现有代上追加。

实测样例（`tests/probe` 是一个只有 1 个 JUnit 5 用例的最小项目，在独立 store 上跑）：

| 步骤 | 命令 | 退出码 |
|---|---|---|
| 默认 warm | `$E warm --workspace _warm-probe --source ./tests/probe` | 0（446 个文件，无 `surefire-junit-platform`） |
| 离线 test | `$E run --workspace probe-a --source ./tests/probe --offline -- test` | 1（`surefire-junit-platform:jar:3.2.5` 缺失） |
| 带测试 warm | `$E warm --from-current --workspace _warm-probe --source ./tests/probe -- -DskipTests=false test` | 0（484 个文件，`Tests run: 1`） |
| 离线 test | `$E run --workspace probe-a --offline -- test` | 0（`Tests run: 1`，2.1s） |

## 级联（LUNA-11）调用示例

```bash
cd /Users/weidian/voglander-env-lab/shared-maven
E=bin/mvn-shared
T=(-pl voglander-repository -am -Dtest=CascadeInviteTicketStoreTest -Dsurefire.failIfNoSpecifiedTests=false)

# 只读复制固定候选
git init -q src/luna11-pr159 && git -C src/luna11-pr159 remote add origin https://github.com/lunasaw/voglander.git
git -C src/luna11-pr159 fetch --depth 1 origin pull/159/head && git -C src/luna11-pr159 checkout -q FETCH_HEAD
git -C src/luna11-pr159 rev-parse HEAD      # 495e5bb2decf63a4670e248912c202a2f1f21970

# 预热并发布一代（真实执行目标用例，把 surefire provider 也拉进来）
$E warm --source ./src/luna11-pr159 -- "${T[@]}" -DskipTests=false

# 定向回归：真实 SQLite + 票据消费，离线
$E run --workspace luna11-a --source ./src/luna11-pr159 --offline -- "${T[@]}" test
```

Dot 复跑最终候选：`$E run --workspace dot-final --source <候选目录> --sync --offline -- "${T[@]}" test`。

## SIP（LUNA-10 / LUNA-13）调用示例

```bash
cp /Users/weidian/voglander-env-lab/sip-acceptance/prepare/pom-sdk.xml src/sip-sdk-probe/pom.xml   # 只复制
$E warm --from-current --workspace _warm-sip --source ./src/sip-sdk-probe -- dependency:resolve
$E run  --workspace sip-sdk --source ./src/sip-sdk-probe --sync --offline -- dependency:resolve
```

LUNA-13 的 Java 依赖改走 `mvn-shared warm/run`，不另建 `~/.m2` 子目录或 Maven 卷。

## 回滚与复核

```bash
$E info                         # current / previous / 失败 staging / 锁持有者
$E verify                       # 按清单复核 current；--generation <id> 复核指定代
$E rollback                     # current 与 previous 互换（需写锁）
```

## 复现检查

```bash
cd /Users/weidian/voglander-env-lab/shared-maven
tests/inject-publish.sh          # 在 staging 篡改一个 .sha1：publish 必须拒绝，current 不变
tests/concurrent.sh              # 一次 warm 与两个 Git worktree 并发；产物与 install 隔离
tests/lock.sh                    # 临时锁文件：空闲能跑、被占才 75、命令不存在 127、kill -9 后释放、旧 token 被拒
tests/orphan.sh                  # 异常退出后的 Maven 容器：需要一个能离线 test 的代（见上）
# 上游错摘要：tests/faulty_mirror.py 只监听 127.0.0.1，把一个 .sha1 改成全 0
python3 -I tests/faulty_mirror.py --port 18978 --corrupt gb28181-server-1.8.10.pom &
MVN_SHARED_SETTINGS=$PWD/tests/settings-faulty.xml \
  $E warm --workspace _warm-faulty --source ./src/sip-sdk-probe -- dependency:resolve   # 预期 exit 1
kill %1
```

`tests/settings-faulty.xml` 只有一个 `mirrorOf=*` 指向 `http://host.docker.internal:18978`。

## 已知坑和排查方法

| 现象 | 原因 | 处理 |
|---|---|---|
| `no published generation yet` | 还没有成功发布过 | 先 `warm` |
| `writer lock busy, owner: {...}` | 另一个写者在跑 | 看 owner 里的 pid/role；锁随进程退出自动释放，不要删锁文件 |
| `failed verification; current pointer unchanged` | staging 有摘要不符或缺 sidecar | 看日志 `PROBLEM` 行；换网络或上游后重新 `warm`，不要放宽校验 |
| `Checksum validation failed`（warm） | 上游返回的文件与 sidecar 不符 | 同上；staging 保留做证据，`clean --failed` 清掉 |
| `… has not been downloaded from it before`（离线） | 当前代缺插件或 provider | 用 `warm --from-current` 加上缺的范围；离线 `test` 见“离线 test 的预热边界” |
| `run` 退出码 75，`writer lock busy` | 同一工作区已有 `run` 在跑，或上一个 `run` 的子进程还活着 | 等它结束；`info` 看容器，不要删锁文件 |
| `bind source path does not exist: /host_mnt/…` | 目录刚重建，Docker Desktop 文件共享未同步 | 等几秒重试 |

## 清理本任务资源

```bash
$E clean --workspace <name>      # 删除一个工作区
$E clean --failed                # 删除失败的 staging（拿写锁，不会打断正在跑的 warm）
$E clean --stale                 # 删除本检出目录下、拥有者已退出的 Maven 容器
```

工具不提供删除已发布代的命令。需要释放空间时，确认目标不是 `current`/`previous` 后手动 `chmod -R u+w store/generations/<id> && rm -rf store/generations/<id>`。

旧缓存 `cache/m2repo` 未通过校验（1,093 个构件中 20 个摘要不符、4 个缺 sidecar），新入口不再读取它，也没有修改或删除它。

### 异常退出后的 Maven 容器

每个 Maven 容器带这些标签：`lab.mvn-shared.instance`（本检出目录的摘要）、`lab.mvn-shared.lock`（拥有它的锁文件：warm 用 `store/.writer.lock`，run 用 `work/<name>/.run.lock`）、`lab.mvn-shared.token`（拿锁时的随机 token）、`lab.mvn-shared.role`。`run` 现在也要先拿工作区锁（`--timeout 0`，被占立刻返回 75）。

- `TERM`、`INT`、`HUP`：脚本捕获后先 `docker rm -f` 自己的容器，再以 `128+信号号` 退出。
- `SIGKILL` 不能被捕获，脚本没有机会清理。只杀父 shell 时，`docker run` 子进程继承了锁，仍算活着：`clean --stale` 保留它的容器，同一工作区的下一个 `run` 返回 75；子进程结束后下一个 `run` 正常运行。整组进程都被杀时，锁由内核释放，容器失去拥有者，`clean --stale` 或下一次拿到同一把锁的 `run`/`warm` 会删掉它。
- 判定只看锁：锁空闲，或已被另一个 token 持有，才算拥有者已退出。锁文件找不到、标签缺失时一律保留。没有本检出 `instance` 标签的容器永远不碰。

## 未确认项

- `voglander-web` 下的级联用例未预热、未跑（小范围回归）。
- 完全断网的冷启动未验证；离线证明是“已发布代 + `-o`”。
- 拥有者判定基于本机 `flock`；锁文件在网络文件系统上或 store 被多台机器共用时不适用。
- 现役 store 里已有的 LUNA-11 代是带测试预热的，含 provider；这次没有对它重新验证。
- Central 的 `.sha1` 和构件来自同一来源，只能防传输损坏和缓存污染，不能防上游被投毒；没有做 PGP 签名校验。
- Mac 上 Docker（linuxkit aarch64）的耗时不代表生产 Linux。
