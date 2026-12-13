# 静态插件上传验收：Mac ARM64 独立容器

**结果：通过两条真实跨进程用例（静态校验而非插件运行）。** 源码固定为 [Java 与签发 broker](https://github.com/lunasaw/voglander/tree/5a715f775ec584343815ad2e16442c7936058917) 和 [Python 静态校验器](https://github.com/lunasaw/voglander/tree/792aba156c396b8dd689235f21bf4edfab154dfa)。Java 使用 1.0.26 真实 SQLite 表。全部由 Mac Docker Desktop 的 Linux ARM64 容器执行；证据不等价于原生 linux-amd64 rootless Podman。

| 测试 | 实测结果 |
| --- | --- |
| 正例合成 ZIP（4,306 B） | Java 持久化 `QUARANTINED` → 私有 Unix socket → Python broker → 独立 Python validator → Ed25519 签名回执。Java 验签、复核 ZIP 与原始 manifest SHA，变为 `ACCEPTED`，获得登记回执；没有放行发布。 |
| 篡改成员（4,304 B） | 修改模型字节但保留原声明。静态校验器退回拒绝码，Java 映射 HTTP 422，仍为 `QUARANTINED`，无登记回执。 |
| 隔离/清理 | 三容器均 `--network none`、只读根文件系统、UID/GID 65534、去掉全部 capabilities，无宿主 daemon socket。validator 看不见 /wire，签发私钥只在 broker 内存；跨校验边界只有受限 4 MiB 临时卷，UDS 使用独立 128 KiB tmpfs。两次请求后两个卷及三个容器均已删除（剩余数 0）。 |

- 正例 ZIP SHA-256：`b17bd08da62aec56a28291dae8758d20530e7eaec16c85e6bc3eab8a4c5f9dac`。
- 篡改 ZIP SHA-256：`8e1617273f1518b46a4d10a2c987759837897965493325ea2e760d1598ed8382`。
- 原始 manifest SHA-256：`aaa6275801fe7c4215171e284480104ceb69f81d19785162a5df9dd532c24805`。
- 回执中固定的 fixture validator SHA-256（校验源码、schema、投影和锁文件串接）：`1999e0dda63d8a01bf6eb8d7112f953e4399383180be4132dc6b259f4bdbbc78`；不是生产 OCI 镜像摘要。
- 本机预加载 image config digest：Python `sha256:14dd6748857d2faf9ce022e3487dc479fb717628cc8aef6de5c04a7bd4e2a116`，Java `sha256:e46c5cbe19bc81a4422b94f45786ae3f9527352c25b740c5af3315b3065109b4`，均 `linux/arm64`。生产 rootless Podman 启动、目录/镜像审计、资源回收和 Linux amd64 尚待正式实机；此 fixture 用预启动 Docker validator 和受限 exchange tmpfs 代替生产启动器，其余 broker framing/签发、Java 验签和 Python 静态逻辑是真实源码。

## 复跑

[验收目录](../../../plugins/vision-runtime/intake/acceptance/arm64/) 只供人工执行，无部署入口和 GitHub 重型工作流。先在本地 Git 物料中取上述两个 commit，准备新临时目录（不要复用任何现用服务路径）：

```sh
export VOG_REPOSITORY=/path/to/local/voglander
export FIXTURE_DIR=$(mktemp -d)
export JAVA_FIXTURE_DEPS=/path/to/read-only/BOOT-INF/lib
bash plugins/vision-runtime/intake/acceptance/arm64/prepare.sh
# 分别按目录中 requirements.lock 准备两组 linux/arm64 CPython3.12 musllinux wheels。
# runner 只使用预加载镜像和 wheelhouse，无回退外部索引。
bash plugins/vision-runtime/intake/acceptance/arm64/run.sh
```

仅在正式 rootless Linux 验收通过后再考虑开启生产功能。该切片没有执行上传代码、安装 ZIP 内 Conda、跑 CPU/GPU 模型、接设备或媒体、处理真实人脸，亦未部署任何服务。
