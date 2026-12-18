# 受管级联媒体节点

仅用于显式启用的 Voglander 配对站点。每个节点运行一个 Linux 监管进程及其直接启动的一个 ZLMediaKit 前台进程。站点经双向 TLS 使用监管端口。现有 SIP 对端、通道、设备网络和媒体目的地址的授权仍由 Voglander 核验。监管进程不接受从 SIP 或设备返回的管理地址。

## 运行前提

- Linux，Python 3.10+，内核支持 pidfd，同一 UID 可读取子进程的 procfs 文件描述符及网络表。使用隔离网络及 PID 命名空间。无需特权、宿主机进程信息挂载或容器引擎套接字。
- 为每个站点和节点签发不同的证书。节点验证站点客户端的 CA 和叶证书 SHA-256，站点验证节点的 CA、主机名和叶证书 SHA-256。仅在受限管理网络上监听，对连接数、来源及请求速率做限制。校准两端时钟。启用前核对证书有效期。
- 受管节点独占 ZLM 写入权限。隔离原生 HTTP 管理、RTMP 发布、RTSP 推送和其他媒体写入入口，仅允许本机可信组件和指定对端访问所需服务。禁止其他客户端绕过监管器写入受管资源。通用管理接口和公众网络不能直接触达该节点的写入接口。限制到授权摄像机和给定 RTP 接收端的网络出口。
- 使用受保护的外部配置，保留现有业务所需的 Hook。配置明确的 `general.mediaServerId`、`http.port` 和 `api.secret`，关闭 `api.apiDebug`，禁止在日志中记录凭据。HTTP 管理端口须从本进程的 IPv4 回环可达。进程身份同时核对实际二进制文件、pidfd、反向 TCP 地址端口及子进程持有的套接字 inode。单独的节点名称、心跳或回调不构成身份证明。
- 下级录像还要求本机可用的 `rtmp.port`、FFmpeg、GStreamer，以及受信的 [Profile G 工作进程](../../scripts/cascade-e2e/profile-g/archive-worker.py)。运行前按[录像说明](../../scripts/cascade-e2e/README.md)准备插件。当前支持单段 H.264、最长一小时、UTC 秒级区间。凭据通过进程标准输入传入。未提供录像程序时无法启动受管录像。

## 启动

站点配置中的节点标识、角色和站点名要与命令匹配。证书与配置路径由运维提供。上级使用 `UPPER`，下级使用 `LOWER`。下级启动示意如下。

```sh
client_pin=$(openssl x509 -in "$SITE_CERT" -outform DER | openssl dgst -sha256 -r | cut -d' ' -f1)
exec python3 -B deploy/managed-media/supervisor.py \
  --zlm-bin "$MEDIA_SERVER" --config "$ZLM_INI" \
  --site "$SITE" --node "$NODE" --role LOWER \
  --bind "$MANAGEMENT_IP" --port "$SUPERVISOR_PORT" \
  --cert "$NODE_CERT" --key "$NODE_KEY" --ca "$SITE_CA" --client-pin "$client_pin" \
  --archive-worker "$ARCHIVE_WORKER"
```

监管器提供 `POST /v1/media`。站点通过 `identity` 取得本次启动的随机标识。上级用 `open` 创建专用 UDP 接收端，下级用 `start` 建立摄像机来源和 RTP 发送。每个动作核对站点、节点、角色、代次、一次性挑战、申请、所有者和专用流。重放或冲突不会重新执行启动。使用 `stop` 关闭本次资源，然后由 `proof` 逐次回读。

## 故障与恢复

同一进程串行处理命令。启动回执不确定时，即使后来查不到流也不签发终态。关闭意图早于启动到达时禁止迟到启动。下级回读代理和流列表、确认本次发送端口已释放、录像进程均已结束。上级回读媒体和监听列表并确认端口已释放。任一网络请求异常、响应异常、旧代、未知申请均不能证明资源消失。站点仅在双端两次同代证明及持久化条件更新均成立后释放对应组合租约。

每个启动周期内保留全部命令记录，最多接收 100,000 个不同申请，达到上限拒绝新申请，已有记录仍可核对。每个请求体最大 16 KiB，时间戳允许过去 10 秒至未来 1 秒，最多保留 4,096 个尚未过期的挑战。时钟回拨时暂停接收，直至恢复。

计划换证、重启或回滚前先停止新分配并排空活动会话，确认应用端完成回收。停止监管进程时其子进程一并结束。任何重启都会产生新代次，不能恢复旧申请的终态证明。保留未核实的租约和记录，由运维核对两端原始资源及命令，不按超时清除。

## 验证

在本目录执行单元测试。独立媒体测试必须在隔离 Linux 容器运行，使用具备 Python、OpenSSL、FFmpeg 和 ZLM 的受信镜像，测试自行生成临时证书和配置。

```sh
python3 -B -m unittest -v test_supervisor
docker run --rm --network none --mount type=bind,source="$PWD",target=/managed,readonly \
  --entrypoint python3 "$ZLM_IMAGE" -B /managed/verify.py --zlm-bin /opt/media/bin/MediaServer
```

独立媒体测试启动两个监管器，验证双向 TLS、身份错误、命令重放、同名重启换代、合成直播上下游解码、单端保留及双端终态。站点票据、数据库回收、SIP 和录像由双站验收另行验证。
