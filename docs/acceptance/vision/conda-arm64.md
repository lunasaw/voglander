# Conda 离线安装补充验收：Mac ARM64

**真实安装与最小受审 CPU 自检均通过。** 这是 [#151 runner](https://github.com/lunasaw/voglander/pull/151) 固定提交 [792aba15](https://github.com/lunasaw/voglander/tree/792aba156c396b8dd689235f21bf4edfab154dfa) 的安装子阶段，在 Mac Docker Desktop 的 Linux ARM64 容器验证。没有改动 runner 的（`linux-64/amd64` + 原生 rootless Podman） 发布门槛；正式 Gate 未验。

| 检查 | 可验证结果 |
| --- | --- |
| Conda 启动器 | 官方 [Miniforge 25.3.1-0](https://github.com/conda-forge/miniforge/releases/tag/25.3.1-0) ARM64 启动器；SHA256 `a57c9e3d6c0c449c0283fd07e0bfa30d95eb8d547a14e8dc06c606405d01a7f0` 匹配 GitHub asset 与上游 checksum，启动 Conda 25.3.1。此可信启动器有单独卷，不是被验收的目标环境。 |
| 清华镜像备包 | 取固定启动器的公开 conda-forge 记录，递归选 Python 3.12.11、pip 25.1.1 的 linux-aarch64/noarch 依赖闭包。清华实际传输 24 个原包，共 27,636,137 bytes，24/24 SHA-256 与上游记录一致；逐包离线读取归档目录，未发现安装或激活 hook。另一个清华 PyPI 公开 wheel 也按 SHA 固化。 |
| 真正空 prefix | 安装容器 UID/GID 65534、只读根镜像、`network=none` 且无非回环路由；启动前目标 `/opt/vision/env` 不存在、新 `CONDA_PKGS_DIRS` 目录 0 项。使用 #151 `read_locks` 的本地 `file://` explicit lock，实际 `conda --no-plugins create --offline --no-default-packages --copy`，目标写出 24 个 Conda 记录；哈希限定 `pip --no-index --require-hashes` 安装 1 个 wheel，`pip check` 通过。 |
| CPU 自检 | 第二个无网、只读根、非 root 容器只读挂载新 prefix 与审批后的仓库合成 fixture，未挂 bootstrap 或包 cache。阳性 `fixture.bright-span` 一条，brightSamples=2；阴性 0 条。规范化输出 SHA256 `9cb97ace7092a4b5b59515438234903e89a4c73d2df0fdb6cf963193bb2b4035` 与固定预期一致。 |
| 清理 | 专用容器与临时卷均删除、剩余 0；未改用用户现有 Conda，也未连接媒体、服务端口、相机或外部数据。 |

记录摘要：闭包 JSON SHA256 `db3aeac75e7a7a4b935dcf944c56b7591bd7733614e53a0ae356dfb8f64c42ae`；本地 explicit lock `3228b14ba44cca3b67c430c3422f5e689fc5a7f4ff31e34db4bded464ecd213a`；安装容器日志 `fc016de84d5d964063c6b26ce50a77d667532c187f75e836836198899ea974c5`；两个容器配置 `1e4f8711ccade3fa86aab262772130a67b65e1cb70b02d74cce8eb9936b34c29`。

## 手工复跑

[夹具与包锁](../../../plugins/vision-runtime/runner/acceptance/arm64/) 仅供隔离 ARM64 验收。预载本次固定的 Linux ARM64 Maven/Temurin 17 镜像：本地 image ID `sha256:e46c5cbe19bc81a4422b94f45786ae3f9527352c25b740c5af3315b3065109b4`；对应发布镜像摘要 `docker.m.daocloud.io/library/maven@sha256:e4a7ace3dc0d645ed97f8d9ad0b0d3f0b14fa8d150138f27f116d7105a639b82`。本地 Git 必须包含上述 #151 pin；只用新临时目录。

```sh
export FIXTURE_DIR=$(mktemp -d)
export VOG_REPOSITORY=/path/to/local/voglander
bash plugins/vision-runtime/runner/acceptance/arm64/verify.sh
```

复跑脚本先联网准备可核来源的公开归档，再在相互独立的容器断网安装和自检。仓库不提交第三方安装器、包归档或 wheel。结果仅证明真实离线安装和一项合成数值 CPU 自检，不是正式 x86 runner、GPU、模型推理、人形/人脸、追踪、录像、生产性能或发布验收。不自动开启能力及工作流。
