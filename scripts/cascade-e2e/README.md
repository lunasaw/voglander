# ONVIF → GB28181 级联实流验收

在独立 Linux 验收环境运行，不要连接生产 Redis、媒体节点或设备。需要 JDK 17、Python 3、ffmpeg/ffprobe、Redis、ZLMediaKit，以及 Onvif-Proxy 模拟器的 0.1.2 可执行 JAR（Maven Central）。先打包 Voglander，再运行：

```sh
export VOG_JAR=/absolute/path/to/voglander.jar
export ZLM_BIN=/absolute/path/to/MediaServer
export ONVIF_SERVER_JAR=/absolute/path/to/onvif-server-0.1.2.jar
export CASCADE_REPORT_DIR=/absolute/path/to/private-evidence
bash scripts/cascade-e2e/run-onvif.sh
```

验收通过要求：独立 SIP 上级收到本级 REGISTER，并实际检查摘要；收到 Catalog 里的映射国标 ID；用该 ID 发起点播，收到 SIP 200 和有效的 Contact；按 SSRC 和 PT 实收 RTP/PS，解码 10 帧 H.264；主动 BYE 后媒体节点不再有该 ONVIF 代理流。进程需要独占测试端口。仅从脱敏后的 upper-wire.jsonl 取证，勿直接分享进程日志或测试数据库。

本脚本的上级账号兼容目前 SIP 1.8.9 的级联认证行为，配置了回环上级平台和已启用的明确映射。范围仅为 ONVIF 默认码流实时点播，对上使用 UDP RTP/PS。级联 ONVIF 回放、下载、对讲和生产网络未验，不从本测试推断支持。

## 两套 Voglander 的正式接口与控制台

使用与上面相同的 Java、ZLM、ONVIF 和 Redis 环境变量，另指定构建后的 Vben 与浏览器：

```sh
export VOG_FRONTEND_DIST=/absolute/path/to/apps/web-antd/dist
export VOG_PLAYWRIGHT=/absolute/path/to/frontend
export CHROME=/absolute/path/to/chrome-headless-shell
bash scripts/cascade-e2e/two-voglander.sh
```

脚本启动两个独立 Java 进程、两个 Redis、两个 ZLM、两个临时数据库及独立 ONVIF 模拟器；测试器只调用管理 HTTP API，不产生 SIP 请求、也不向上级注入 RTP 或设备记录。先通过上级生产点播 API 解码，再从 Vben 上级设备详情点播、验证页面真实帧，关闭后轮询确认两级 ZLM 都清理。未提供浏览器变量时只验生产 API，不能算页面验收。设置 `CASCADE_BROWSER_ONLY=true` 可单独复跑浏览器场景。播放器引用归零后，由现有调度器发 BYE，当前默认最多需要约一个调度周期，不要求关闭瞬间销毁。

两个 SIP 客户端的监听端口必须不同，即使其中一个实例配置为只做上级，不能复用同一回环端口。当前仍使用原 SIP SDK；下级的全局 Client ID 必须与参与本次级联的本级 ID 一致。验收边界是本机隔离模拟和 UDP 实时点播。

## ONVIF Profile G 档案级联（可选实验功能）

默认关闭。下级与媒体节点在同一台机器、ZLM API 地址为 127.0.0.1，开启下级的 `voglander.onvif.cascade-archive.enabled=true`，指定随本仓库部署的 `scripts/cascade-e2e/profile-g/archive-worker.py` 的受信绝对路径，并设置 `voglander.onvif.cascade-archive.local-rtmp-port`。需要具备 ONVIF rtspsrc、H.264 depay/parser 和 FLV mux 的 GStreamer，以及 FFmpeg；只在合成隔离环境中验证。现限制为 H.264、单段完整覆盖、每次不超过 1 小时、本机桥接、GB UDP，最多 4 个归档会话。没有直播回退；没有覆盖的搜索返回空，尝试点播被拒绝。向上级不暴露源 RTSP 地址/凭据。凭据通过本机工作进程标准输入传输，不出现在命令参数或日志。部署应对工作进程施加与已授权摄像机一致的网络出口策略。

[ONVIF Streaming §6.5](https://www.onvif.org/specs/2206/ONVIF-Streaming-Spec-v2206.pdf#page=29) 的 UTC Range 与 ONVIF Replay Require 头由单独工作进程处理。GB SDP 接收 Unix/NTP 两个有界时钟编码，不接受混用；无时区的国标查询按平台系统时区处理，两个级联平台需按部署约定设置时区。同对话控制需单独开启。下载、多厂商、真机及跨网集群未验。

合成验收：设置 `TZ=UTC` 后，用两套真实 Voglander、独立 ONVIF SOAP 设备模拟器与配置为严格绝对 UTC 时间窗的 RTSP 夹具。执行 `two-voglander.sh` 时设置 `CASCADE_PROFILEG_VERIFY=true`、`CASCADE_PROFILEG_WORKER` 和 `CASCADE_PROFILEG_CAMERA` 为本目录 `profile-g/archive-worker.py` 和 `profile-g/fixture-rtsp.py` 的绝对路径。除原有工具和 JDK 外需安装上述运行时。断言上级按映射通道得到两条独立查询、从真实上级媒体解出红/蓝帧，再用片内偏移发起新的回放对话并针对确切子区间解出绿帧，空时段拒绝点播，不退回直播，停止后上下游资源消失且相机收到三个 TEARDOWN。

### 可选的同会话回放控制

下级保持默认配置时，普通 ONVIF 录像的 SIP INFO 仍应答 501。仅在已开启录像、受信工作进程与相机均支持时，为普通回放另加 `voglander.onvif.cascade-archive.control-enabled=true`。非法布尔配置会在装配录像组件时阻止启动。回滚时关闭该项并排空已建立的回放。原生国标透传及受管媒体链路沿用原路径。

- 在受信目录成套部署 [archive-worker.py](profile-g/archive-worker.py)、[profile_g_control.py](profile-g/profile_g_control.py) 和 [profile_g_rtsp.py](profile-g/profile_g_rtsp.py)。需要 Linux、Python 3、GStreamer 的 RTSP、appsrc、H.264 depay/parser 和 FLV 插件。隔离环境使用 GStreamer 1.24。未协商控制版本的旧工作进程继续读取单次请求。
- 工作进程只连接已核准的 RTSP 地址，要求 SDP 同源、H.264、TCP 交织通道 0/1。相机需在 OPTIONS 中声明 PLAY、PAUSE，接受 `Require: onvif-replay`，并在 PLAY 应答确认相同 Session。工作进程保持同一连接。点播启动后，一次只处理一条命令。
- 遵循 [ONVIF Streaming §6.5、§6.10](https://www.onvif.org/specs/stream/ONVIF-Streaming-Spec.pdf#page=30)。续播沿用暂停点。片内定位按原录制起点换算为 UTC 秒级 Range，起点必须早于终点，终点不能超出请求区间。倍速允许 0.25–8。定位和变速要求设备回读相同的 Range 或 Scale。暂停及倍速参与剩余媒体时间计算，单次会话墙钟时间上限为一小时，另有原工作进程退出宽限。设备、上级和媒体节点自己的空闲超时仍然生效。
- 仅同一 SIP 对话及授权通道、同一 RTSP Session 和匹配 CSeq 的设备成功应答可返回 200。无控制能力为 501，设备拒绝、超时或回读不符为 502，繁忙为 503，参数或媒体类型错误为 400 或 415，授权失效为 403，会话已失效为 481。上级 HTTP 入口和错误结构不变。

在工作进程的 Linux 环境中运行 `python3 -B scripts/cascade-e2e/profile-g/test_profile_g_rtsp.py -v`，验证发送前、等待中或鉴权时停止不会补发命令。仅匹配的首次 401 经协商后可重试一次。结束时只发一次 TEARDOWN。

在原合成验收命令上添加 `CASCADE_VALIDATE_ONVIF_INFO_REJECTION=true`，验证关闭时与仅开启 `CASCADE_PROFILEG_CONTROL_ENABLED=true` 但设备未声明 PAUSE 时均拒绝控制且继续出流。另一次同时设 `CASCADE_PROFILEG_CONTROL_ENABLED=true` 和 `CASCADE_PROFILEG_CONTROL_VERIFY=true`，让 [双会话验收](profile_g_controls.py) 对同一相机发起两次回放。独立解码两路上级输出，核对原通话标识、暂停和续播时的实际帧、定位前后颜色、倍速帧数、另一会话的连续性、拒绝和迟到应答，最后检查两个 TEARDOWN 及媒体清理。仅使用隔离的合成设备。

## 级联信令恢复与 SIP/RTP 分离

下级只把收到 SIP 成功应答的 Keepalive 当作上级存活；连续三次失败或超时，触发一次 REGISTER 恢复。注册仍在等待应答时不重复发起；失败后下一个心跳周期重试。定时续期仍独立运行。恢复的是平台注册、目录和新点播能力，不承诺现有跨级视频会话无缝续播。

当上级 SIP 和 RTP 接收节点不在同一地址，默认仍只向通过身份和传输检查的 SIP 对端发 RTP。需要在下级显式配置每个上级的媒体接收 IPv4 地址，不接受 SDP 自报的任意目的地址。例如：

```yaml
gateway:
  cascade:
    adapted-rtp-destinations:
      "34020000002000000099": "10.20.0.44"
```

该配置不改变上级 SIP 认证、地址校验或通道授权。由部署方确保配置的地址受信且可路由，按需限制媒体网络出口。此项没有启用 NAT、TCP RTP 或任意地址代理。

在受控 Linux 验收环境用 `CASCADE_RECOVERY_VERIFY=true CASCADE_SPLIT_NETWORK_VERIFY=true bash scripts/cascade-e2e/two-voglander.sh`。用不同回环 IP 绑定两个真实 Voglander 的 SIP，并将上级 ZLM 设在第三个地址。先确认实流/释放，然后挂起上级进程，以实际 SIP 响应消失触发恢复；恢复进程后要求自动注册成功、原通道映射无重复、新点播再次真实解码且两端释放。该测试能覆盖不同 SIP/RTP 地址及协议恢复，不等价于两台真实主机、网关/防火墙或 NAT 测试。

### 上级平台的 UDP NAT 端点

上下级经固定非对称 NAT 通信时，可以在下级为每个上级配置实际收到的 UDP 源端口及可选源 IP。以下示例的配置键为上级平台国标 ID。省略 `ip` 时沿用该平台的 `platformIp`。

```yaml
gateway:
  cascade:
    udp-inbound-endpoints:
      "34020000002000000099":
        ip: "10.20.0.45"
        port: 15060
```

配置端口取值 1–65535，点播、录像查询和设备控制按实际数据包的源 IP 和端口核验。已确认对话内的回放控制沿用对话和来源 IP 校验，允许同地址的不同端口。平台的 `platformIp` 和 `platformPort` 仍用于发送 REGISTER、保活和业务响应。

无此配置时，已上线的上级仍能从登记 IP 使用原 UDP 端点，也保留 NAT 改写源端口而 SIP 路由端口与登记端口一致的兼容路径。如果实际源端口和 SIP 路由端口都与登记端口不同，应配置固定映射。启用固定映射后按映射匹配该上级的独立入站请求。端口动态变化的 NAT 需要部署端固定映射。

### 区域媒体实流验收

设置 `CASCADE_REGIONAL_VERIFY=true CASCADE_SPLIT_NETWORK_VERIFY=true`，使用相同入口；
脚本额外启动西区 ZLM 和一台原生 GB 模拟器。需确保额外的 20082、20554、21935 和 33000–33063
端口未占用。覆盖本区优先、容量触发授权回退、同一媒体节点收/推、切换策略不迁移正在播放的会话及停止清理。
勿把该用例与录像或恢复模式合并在同一个运行中。

### 区域媒体真实故障验证

在区域脚本环境中再设 `CASCADE_REGIONAL_HEALTH_VERIFY=true`。此模式终止脚本自己启动的东区 ZLM，
以第三个媒体节点承载独立的模拟摄像头源，然后重启东区。验证不允许回退会拒绝、配置允许时上级能够
通过西区实际解码、恢复后老西区会话不迁移，新会话回归东区。该测试只作用于脚本启动的隔离进程。
