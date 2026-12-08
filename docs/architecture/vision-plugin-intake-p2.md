# Python 视觉插件：私有制品接收与可信回执

依赖 Java registry #152；本阶段不包含 Python #151 源码及任何 Runner 部署。默认关闭，站点须同时配置 `voglander.vision-plugins.enabled=true` 与 `voglander.vision-plugins.intake.enabled=true`。启用前配置专用私有 POSIX 目录 `voglander.vision-plugins.intake.private-directory`（绝对路径，权限 0700，不是共享上传目录），隔离站点的 `site-key` 固定在部署中。SQLite 幂等自动迁移；MySQL / PostgreSQL 必须先执行相应 `1.0.26-vision-plugin-intake.sql`。

## 当前可复跑

- 站点管理员 `POST /api/v1/vision/plugin-imports`，只接原始 `application/zip` 字节及准确 `Content-Length`，单件 64 MiB，同站点持久配额 8 件（理论占用上限 512 MiB），不接 URL、文件名、路径、重定向或执行参数。响应 HTTP 202 与 Ajax `data:{ticket,state,compressedBytes,zipSha256,acceptedUntilEpochMs}`，其中初始状态为 `QUARANTINED`，不表示校验通过。管理员 `GET /api/v1/vision/plugin-imports/{ticket}` 查状态，不返回摘要导出的服务器路径或 ZIP 字节；普通用户及匿名拒绝。
- SQL 先占用站点配额；服务端随机票据、私有文件、流式 SHA256、写入 fsync、0400 文件和原子移动。正常失败清理；崩溃或不确定清理时保留槽位，不自动释放并造成孤儿对象堆积。此预览没有管理员清理/超时扫描，配额满会返回 429。生产需验收可恢复的补偿和保留/清理策略，不能反复手删或重启清状态。
- Validator bridge 使用同站点 `ticket + zipSha256` 获得只读、有界的字节流。桥接点包括同包 Java 接口和下述私有 UDS 客户端，不存在 HTTP 报告入口。运营方固定 validator 镜像/构建 SHA256（`validator-sha256`）与 Ed25519 X.509 SPKI 公开密钥的 Base64（`validator-public-key`）；私钥只能由外部可信校验服务保管。无密钥或未签证明一律不改变票据，不允许假或任意本地 checker 接管。
- 签名串是 ASCII，行末为 LF（末尾也有 LF），依次为：`voglander.vision.intake.v1`、site、ticket、ZIP SHA256、原始 `plugin.yaml` SHA256、pluginId、version、ASCII 排序后 profile ID 的逗号列表、固定 validator SHA256、过期 UTC 毫秒十进制。最长有效期 10 分钟。接受前校验签名、所属站点、字节匹配、兼容契约并重算私有制品摘要；登记时同样重算。只读回执提供给 #152 `TrustedIntake.find()`，需另行登记生成 `UPLOADED` 版本，绝不直接推进构建、自检或发布。

## 受信隔离接线 / 合并门槛

接线器必须把票据流投送给独立无网、非特权、有 CPU/内存/时间上限的 validator，校验器用 #151 `validate_bundle()`，只解析已批准 ZIP，不执行其中的任何代码。对应字段为 `VerifiedBundle.sha256`、`files["plugin.yaml"]`、`manifest["id"] / ["version"]`、`profile_artifacts.keys()`；仅受信程序确认成功后签发回执。Cloud 现有无 Docker，`unshare -n` 及 bwrap 网络隔离返回 Operation not permitted，未绕过限制运行宿主 Python；因此当前没有完整的生产 validator broker，也不能用 Java 的测试私钥当正式签发配置。

首批注册兼容是 #151 manifest 与 #152 表/API 的子集：稳定 ASCII `x.y.z`，版本每段最多 8 位；插件 ID 至少双段、至多 96 字符；profile ID 每项至多 48 字符、最多 8 个。正式联合验收前让 Python manifest 入口及用户文档使用同一版本的规则；预发布与宽 profile 不能只过 Python 静态校验就假称可登记。须用真实 ZIP → 外部隔离 Python → 签名回执 → Java 读取及登记做正负验收，包括错误密钥、错站点/摘要、重复回执、超时、过期、替换字节、超配额和重启。新选型不得退回应用进程/宿主执行。

## 私有 UDS 协议 v1（默认仍不开启）

额外设置 `voglander.vision-plugins.intake.transport-enabled=true` 和绝对受信 `validator-socket` 路径，才注册管理员 `POST /api/v1/vision/plugin-imports/{ticket}/validate`。请求只有路径票据，不接请求体、URL 或额外参数。路径由部署配置，直接父目录必须是服务身份持有的 0700 目录，socket 是同一身份持有的 0600 文件；应用不会执行启动器、解压器或 Python，也没有普通 TCP 备用地址。部署需要独占该目录、固定 broker 审计身份且不让 validator 子容器接触签名私钥。

客户端一条连接发送 4 字节大端 JSON 长度、JSON `{protocol:"voglander.vision.intake.transport.v1",site,ticket,zipSha256,compressedBytes}`，接长度准确的只读 ZIP，然后半关写。broker 返回 4 字节大端长度及 `{receipt,signature}`，签名是标准 Base64 Ed25519。客户端读写期限 12 秒，响应至多 16 KiB，每 JVM 一条并发验证；缺 broker、超时、帧错误或验证失败保持隔离。不是公开签名/回执输入 API。实现 broker 时，必须先在独立无网非特权环境内执行静态 validator，以 `plugins/vision-runtime/intake/receipt_projection.py` 生成无签名的投影，并在受信进程复核 site、ticket、摘要、验证器版本和有效期后签发。投影只接受静态合同和 Registry v1 的共同子集；超出子集明确拒绝，而且不会静默换 ID、截断 profile 或改写版本。

验证证据分开：
- Mac Docker Desktop ARM64 临时私有 fixture：两个独立 Java PID、固定无网容器（无非环回路由，UID 65534，read-only、cap-drop all），exact Intake/transport 源通过 UDS 正反签名、ZIP 字节与 SHA 校验，socket 已清理。不是正式 linux-amd64 rootless Podman 或真实 Python broker 的端到端证明。
- exact Python #151 `ace25057` 的真实合成 ZIP 静态解析、拒绝不兼容 manifest、解析原始 manifest SHA 和跨语言签名 golden 可通过 `VISION_VALIDATOR_ROOT=<固定检出的 plugins/vision-runtime> python3 plugins/vision-runtime/intake/test_receipt_projection.py -v` 复跑。静态解析验收没有执行 ZIP 代码。
- 普通原生 Linux Maven 默认跑真实 UDS JUnit；Cloud 若明确被宿主拒绝 `socket(AF_UNIX)`，可用 `-Dvision.intake.allow-denied-unix-fixture=true` 只跳过该真实 socket 用例，记录未在 Cloud 执行，不能由其替代 native 验收。

### Rootless Podman broker 隔离边界

`plugins/vision-runtime/intake/uds_broker.py` 是独立、默认不启动的服务入口。受审 operator 提供服务账户拥有的 0700 目录与 0600 Ed25519 PKCS#8 私钥；Java 只配置配对公钥。站点、镜像摘要和 socket 路径均为部署参数，不能由 ZIP、HTTP 请求或 job 决定。生产 broker 仅用固定 `/usr/bin/podman`、rootless 身份和已预载 `localhost/voglander-static-validator@sha256:<完整镜像摘要>`，启动失败不降级到宿主 Python 或 TCP。镜像只带已审核的静态校验器、schema、投影模块与依赖；使用固定 digest 基础镜像和预置哈希锁 wheelhouse，通过 `Containerfile.static-validator` 断网构建，不采用 ZIP 提供的构建、安装或启动脚本。

broker 先验证站点、票据、64 MiB 限制及收到字节的 SHA。只通过 stdin 向已核查的 validator 容器传 ZIP 帧：无网、只读、非 root、丢弃 capabilities、无 host bind、仅受限 noexec /tmp。child 只静态验包、输出 ZIP/manifest 摘要及 profile IDs，不获得签名私钥、宿主路径、媒体、设备或数据库。broker 在宿主进程重验回执字段并确认容器已回收才签发，Java 独立验证签名。错误帧只有 `{errorCode:"..."}`，静态或兼容否决映射 422，摘要/帧错误 400，执行或回收不确定 503；都不推进票据，不暴露内部异常。

复跑：`VISION_VALIDATOR_ROOT=<固定 #151 checkout>/plugins/vision-runtime python3 plugins/vision-runtime/intake/test_uds_broker.py -v`。已验证 exact #151 `792aba15` 消费实际合成 ZIP 并生成可验签名，覆盖错站点、错 SHA、损坏 ZIP、超兼容子集、容器配置和私钥权限。这个测试向 broker 注入静态 validator，不等于正式 Podman 运行。云无 rootless Podman；正式原生 Linux 上必须证明真实容器隔离、私钥不可见、资源回收及应用到回执的配对链路后才启用。Mac ARM64 的前述 UDS 是独立传输证据，不代表正式 OCI、CPU/GPU 推理、视频或发布。
