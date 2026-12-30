# Voglander 单站点部署：国标点播与录像回放

安装后使用原有的 Voglander 登录与设备管理控制台，不需要打开协议验证台。支持通过通道操作发起实时点播、查询设备录像、选择录像片段回放及结束播放。录像来源是前端设备的 RecordInfo，不等于平台代替摄像头全天录像。

**[人员检测单节点部署（Apple Silicon）](VISION-RUNTIME.md)** 介绍如何发布模板、启动持续检测和复核原图。该流程使用 macOS 原生后端和同机 Python worker。下文的 Docker Compose 用于点播和回放，`compose.vision.yml` 与 `compose.vision-tasks.yml` 供合成分析和演练使用，均未配置这套 MPS 推理环境。

**[P0 离线演示包](vision-kit/README.md)** 适用于 macOS 26 Apple 芯片 Mac。解压后双击 `Start.command`，使用独立数据、预置账号与在线模拟通道。接收机器无需安装下文的 Docker 环境。制作压缩包见[打包说明](vision-kit/BUILD.md)。

## 部署

准备 Linux Docker Engine、Compose v2、curl、openssl。在同一父目录下签出前后端匹配分支：

```sh
git clone -b dev https://github.com/lunasaw/voglander.git backend
git clone -b dev https://github.com/lunasaw/voglander-vben-frontend.git frontend
cd backend/deploy/single-site
umask 077
test -f .env || cp .env.example .env
```

首次部署在 `.env` 分别设置 `VOG_JWT_SECRET`、`VOG_ZLM_SECRET` 和 `VOG_ADMIN_PASSWORD`。前两项各用一次 `openssl rand -hex 32`，管理员口令用 `openssl rand -hex 20`。不要将这些值写入 Git、截图或工单。保留已有站点的凭据和项目名。上面的目录布局使用默认 `VOG_FRONTEND_DIR=../../../frontend`。若两仓目录名为 `voglander` 和 `vue-vben-admin`，改成 `../../../vue-vben-admin`。

```sh
docker compose config --quiet
docker compose up --build -d --wait
docker compose ps
```

从宿主机打开 `http://127.0.0.1:8080`，用户名 `admin`，密码是 `.env` 中的 `VOG_ADMIN_PASSWORD`。该密码只执行首次初始化（也替换历史默认密码），不会覆盖用户已经修改的密码。不要把 HTTP 端口直接暴露到互联网。给局域网用户部署 HTTPS 反向代理，并保持 Redis、ZLM HTTP/RTMP、应用 HTTP 和 Hook 不暴露到主机。限流会影响经过同一代理 IP 的登录流量，请由站点管理员按部署调整。

### 宿主机与容器端口

| 用途 | 宿主机默认入口 | 容器内目标 |
| --- | --- | --- |
| 管理端与 API | `127.0.0.1:8080`，由 `VOG_EDGE_BIND`、`VOG_EDGE_PORT` 控制 | Nginx `8080` 将普通 `/api/` 请求去掉一层前缀，转给 `media:18181` |
| 国标 SIP | `5060/UDP` | 主节点 `5060/UDP` |
| 北京媒体 | WebRTC `18000`，RTP `31000–31063` | 同端口，均为 TCP/UDP |
| 上海媒体 | WebRTC `18001`，RTP `31100–31163` | 同端口，均为 TCP/UDP |
| 后端、Redis、ZLM 管理与取流 | 不直接发布 | 后端 `18181`，Redis `16379`，ZLM HTTP `18082`、RTSP `18554`、RTMP `11935` |
| [合成分析插件](../../plugins/synthetic-vision/README.md) | 按需叠加，沿用站点网页 | 与主媒体容器共享网络，内部 `127.0.0.1:18889` |

设备和媒体端口默认仅绑定 `VOG_DEVICE_BIND=127.0.0.1`。本机原生联调使用 `19666 → 19818`，与上表的容器网络分别配置。

### 首次启动与数据卷

- 默认项目名为 `voglander`。正式站点将 `app-data` 挂到 `/data`，数据库是 `/data/app.db`，本地图片在 `/data/.voglander/images`。协议验证台有独立的 `lab-app-data`、Redis 和媒体服务。更换项目名会选择另一套卷，重启前核对项目名和挂载，避免误判数据丢失。
- 正式后端默认开启 `VOG_BOOTSTRAP_OFFLINE_DEVICE_EXAMPLES=true`。第一次初始化时按类别补空，空库可见 3 台国标设备及各 1 个通道、3 台 ONVIF 设备和 1 个禁用的上级平台。这些记录都是离线示例，不发起网络请求，也不能用来启动人员检测。
- 需要空白设备列表时，在首次启动前设置 `VOG_BOOTSTRAP_OFFLINE_DEVICE_EXAMPLES=false`。已有数据会保留，关闭开关不会删除示例。默认不启动在线模拟设备，也不会预置人员检测模板授权、任务或事件。

### 接入真机

1. 把 `VOG_MEDIA_IP` 改为设备与浏览器都可达的宿主机 IPv4；`VOG_DEVICE_BIND` 设置为同一 LAN 接口。
2. 将 UDP 5060 和两个节点的 RTP 范围限制在设备 VLAN，将 WebRTC 18000、18001 的 TCP/UDP 限制在许可播放器网段。不要把这些端口映射到公网。
3. 将设备 SIP 平台设为宿主机地址、UDP 5060、平台 ID `34020000002000000001`；按所用设备注册模式预置设备凭证。设备状态与目录在设备列表出现后，点击通道数进入通道列表。WebRTC 先验收 H.264；不能从模拟验证推断 H.265、厂家私有协议、NAT 穿透或跨门店可用。
4. 点击「实时点播」。切到「录像回放」，按设备当地时间选择不超过 24 小时的范围。页面区分无录像、媒体未就绪、WebRTC 协商失败和未收到首帧。该版本不包含倍速、拖拽定位或多画面值守。

## 外置 GB28181 模拟设备（单台隔离联调）

`compose.external-simulator.yml` 额外启动独立的 `external-simulator` 容器，
复用本套 Compose 后端镜像已有的 Java 和 FFmpeg，不为外置服务再下载系统包。
模拟器源码锁定到 [device-simulator #8 的主干提交](https://github.com/lunasaw/device-simulator/commit/81d9c3c00db59a61cd2851b3f351b1d943bf3beb)。
**仅在新的 Compose 项目启用**，不要对已经运行的现场项目叠加本文件，
也不要与启用内置模拟设备的 `compose.simulator.yml` 混用。普通 `docker compose up` 不变。
需要 Compose v2.24.4 及以上（支持 `!override`、`!reset`）。

默认上游是 **Voglander SIP `127.0.0.1:5060/UDP`**。这里的 `127.0.0.1` 是共享给
Voglander 后端、主媒体节点和外置模拟器的容器网络命名空间，不是 Mac 的地址，
也不是网页端口。上游地址变量 `VOG_EXTERNAL_SIM_UPSTREAM` 只接受 `127.0.0.1`；
当前模拟器版本不支持跨容器网络或跨主机上游。直播走主媒体节点的 UDP 31000–31063，
不向宿主机发布 SIP、RTP 或 RTC 端口。隔离实例关闭云端录制，不接入正式设备和数据卷。

```sh
# 在 deploy/single-site 的独立验收签出目录执行，.env 使用独立的测试值。
umask 077
mkdir -p "$HOME/.config/voglander-external-lab"
export VOG_EXTERNAL_SIM_SIP_PASSWORD_FILE="$HOME/.config/voglander-external-lab/sip-password"
test -s "$VOG_EXTERNAL_SIM_SIP_PASSWORD_FILE" || openssl rand -hex 24 > "$VOG_EXTERNAL_SIM_SIP_PASSWORD_FILE"
docker compose -p voglander-external-lab -f compose.yml -f compose.external-simulator.yml \
  up -d --build --wait external-simulator
docker compose -p voglander-external-lab -f compose.yml -f compose.external-simulator.yml \
  logs --tail=20 external-simulator
```

密码文件由模拟器和这一套 Voglander 的 SIP 服务共享，不要复用真实设备口令。
叠加配置强制校验 REGISTER 口令，缺失、空白或错误口令不会注册成功；
基础 Compose 和内置验证台不启用这个叠加配置。这里的口令校验沿用当前国标 SDK
的 Digest 握手，不等同于传输加密或完整的重放防护。
日志中的 `Registered` 只表示注册成功；需要确认目录和实际出画时，再从正式 API
查询通道并点播。该配置只验证单台合成设备的国标 UDP 直播，不包含 WebRTC、
录像、ONVIF 或压测；如果独立启动 `frontend`，网页默认只绑定宿主机 `127.0.0.1:28080`。

## FFmpeg 验收（独立实例）

保留 `.env` 的回环地址，避免和生产同时占用端口：

```sh
docker compose -p voglander-acceptance -f compose.yml -f compose.simulator.yml up --build -d --wait
docker compose -p voglander-acceptance -f compose.yml -f compose.simulator.yml \
  exec -T backend bash /opt/voglander/seed-simulator.sh
```

模拟端走真实 SIP 注册、目录、录像查询、点播/回放 INVITE；FFmpeg 的两段 H.264 样片通过实际 RTP/PS 送进媒体服务。正式 UI 使用 ZLM WebRTC，不读取样片文件。录像在设备本地时间 `2026-01-01 09:00:00 – 09:00:30`，实时为动态图，录像为独立彩条。默认生产配置不启用模拟设备，Nginx 不转发任何 Lab API。

浏览器自动验收（在前端仓库中执行，使用支持 H.264 的 Chromium）：

```sh
pnpm install --frozen-lockfile
pnpm exec playwright install chromium
# 将验收实例的密码放入 VOG_ADMIN_PASSWORD；不要在命令行或日志中明文输入。
VOG_BASE_URL=http://127.0.0.1:8080 node apps/web-antd/tests/gb28181-product-smoke.mjs
```

报告与截图在 `test-results/gb28181-product/`。可用 `CHROMIUM_EXECUTABLE` 指定所安装浏览器。

## 运维

- `docker compose logs --tail=200 backend media` 查看 SIP 和媒体阶段。生产日志中的地址、设备号、会话信息不要直接公开。
- `app-data` 持久化 SQLite 及应用数据，`redis-data` 持久化 Redis。备份前先停止前端与 backend，再停止 Redis 并备份两个命名卷。SQLite 必须连同可能存在的 WAL/SHM 一起归档，不能热拷贝单个 DB 文件。恢复时保留原属主与权限，准备同版本镜像及原密钥。不要用 `down -v` 停服。
- 升级前记录两仓库提交 SHA，保留旧镜像和卷备份。问题发生时停止新版本，恢复备份并按已记录的 SHA 重建；不要用老程序直接打开可能已迁移的数据库。
- ZLM 密钥首次部署写入本地节点记录。不要只改 `.env` 单边轮换；应停服、从可信管理端同步节点记录与运行配置后再启动。JWT 密钥更换会使旧登录失效。
- 单节点/受信 LAN 是本交付的部署边界。真实摄像头、远程跨 NAT、集群故障转移需在目标网络另做验收。

## SQLite 并发写入

单站点启动器默认设置 SQLite 事务模式为 `IMMEDIATE`，保留 WAL 和 5 秒锁等待。设备注册先读后写时，默认的延后模式可能在升级旧读快照时立即失败；这项配置把写锁竞争提前到事务开始。它不修改数据库结构和其它数据库配置。

如在站点的混合读写负载下发现锁等待升高，可在 `.env` 设置 `VOG_SQLITE_TRANSACTION_MODE=DEFERRED` 并按正常运维流程重启应用。回退可能重新出现并发注册失败。不能只凭 SIP 200 判断注册成功，请检查设备记录、心跳和目录归属。实测对照和边界见 [GB28181 压测记录](tests/GB28181-BENCHMARK.md)。

## 单站点云录像

- 默认开启对**实际点播时段**的国标云端录制，非全天值守录像。不录设备录像回放、不录其他节点或任意推流。末位观看者退出后，ZLM 停录并完成最后一个片段；直播会话本身仍按正常延迟回收。点播过程中按 60 秒分段，云端录像列表只返回已完成的片段。
- 设置 `VOG_CLOUD_RECORDINGS_ENABLED=false` 可停用新录像及播放接口。云录像落在独立的 `cloud-recordings` 命名卷，媒体节点可写，Voglander 服务只读；需要为该卷预留空间并按站点政策监控、备份和清理。停用开关不会删除已有录像。
- 通道点播窗口的「录像回放」仍查询设备侧 RecordInfo。「云端录像」查询同一设备通道在平台录制的文件，使用单文件限时凭证与 HTTP Range 播放。不要把录像卷或 ZLM 管理端口对外暴露。
- 在已有模拟验收环境运行前端 `node apps/web-antd/tests/gb28181-cloud-recording-smoke.mjs`，验证自动录制、平台列表、浏览器出画、HTTP 206 和非法凭证拒绝。


### 高德事件地图

使用 `compose.map.yml` 同时配置 `VOG_AMAP_JS_KEY`（高德 Web 端 JS API Key）和
`VOG_AMAP_JS_SECRET`（同一 Key 的安全密钥）；仅把它们放在部署环境的私密配置中。
单站点前端将浏览器的 `/_AMapService/` 转到后端的限定路径代理，不需要复制示例 Nginx
配置。自定义反向代理需将该前缀保留给后端，避免 SPA 将路径回退成 HTML。
配置部署域名和相应高德服务权限；卫星瓦片由官方 SDK 直接加载。步行规划不可用时不合成直线。

#### 天眼参考路线（独立的 Web 服务凭据）

浏览器底图继续使用上述 JS API Key 和安全密钥。后端步行／驾车用**独立的高德
Web 服务类型 Key**。JS Key 或 JS 安全密钥都不能替代；错配的典型上游响应为
`USERKEY_PLAT_NOMATCH (10009)`。域名限制应配置在 JS Key，服务端 Key 按环境和
高德控制台支持的策略限制。切勿把 Web 服务 Key 放进前端环境变量。

单站点管理员也可直接在「业务设置 → 高德地图 → 路线规划 Web 服务 Key」保存、换发或移除该 Key。业务设置独立加密落盘，只显示是否已保存，不回显 Key，下次路线请求即生效，无需重启。若部署层已有显式路线 Key 或挂载文件，以部署层为准。

有批准的隔离环境时，由密钥管理系统把 Web 服务 Key 挂载成仅应用可读的文件，
只给 `TY_AMAP_WEB_KEY_SECRET_FILE` 配置文件路径，不给它填 Key 内容。进行部署
编排时按站点既有 Compose 文件列表添加 `compose.tianyan-route.yml`；此叠加只挂载
密钥，不自动启用天眼功能。非 Compose 部署可用
`voglander.tianyan.amap-web-service-key-file` 指定容器内绝对路径。不同时配置
兼容的内联属性 `voglander.tianyan.amap-web-service-key`。没有配置路线凭据时，
底图与证据流程可继续，页面显示参考路线不可用，不生成直线。

在获准的隔离演练环境使用 `TY_REQUIRE_ACTUAL_AMAP_ROUTES=1` 验证 A→C、C→A
驾车和 A→B 步行；凭据、上游完整请求 URL 和会话令牌不进入日志或验收产物。

### 双节点开箱集群

默认 `docker compose up` 同时启动两个生产媒体节点：`zlm-product`（北京，
`beijing`）和 `zlm-shanghai`（上海，`shanghai`）。注册时写入离线元数据；
只有各自容器实际发出的心跳才更新在线状态，媒体 API/Hook 不对宿主机公开。
节点初始化不会创建媒体流或调度租约。[离线示例](#首次启动与数据卷)由单独的开关控制。独立协议验证台另有内部媒体容器和
独立数据域，不进入生产节点列表。

首次启动初始化两个区域及其节点，调用集群页能力/协议检查即可确认各节点
实际可连接。区域调度默认关闭；管理员可在区域编排配置页面绑定真实设备
和启用调度，服务重启不会覆盖已保存的编排策略或已有节点资料。北京保留
既有节点标识、录像挂载和普通播放优先权；上海有独立录像数据卷，当前
单站云录像索引仍以原北京地址为准，不把上海节点加入既有索引冒充可回放。

生产建议按默认映射保留 SIP 5060、北京 RTC 18000/RTP 31000–31063、上海
RTC 18001/RTP 31100–31163，通过 `VOG_MEDIA_IP` 宣告设备可访问的 IPv4。
Mac 与 Linux Docker 均需使用相应宿主架构的 ZLM 镜像；检查镜像平台，
如镜像仓库提供的平台不匹配，用 `VOG_ZLM_IMAGE` 指向可信的同架构固定镜像。
项目级镜像前缀不修改 Docker 全局设置。仅并行验收时可用
`VOG_SIP_HOST_PORT`、`VOG_PRIMARY_RTC_HOST_PORT`、`VOG_PRIMARY_RTP_HOST_RANGE`、
`VOG_SHANGHAI_RTC_HOST_PORT`、`VOG_SHANGHAI_RTP_HOST_RANGE` 和 `VOG_EDGE_PORT`
移开宿主端口；这些覆写不改容器内监听/SDP 端口，不用于宣称实际跨 NAT 播放。

只在测试栈上执行 `python3 deploy/single-site/tests/stock-media-cluster-smoke.py
--project vg-stock-<test> --port <edge-port>`。探针要求 Docker 原生架构、两个不同
真实节点、各至少两次新心跳增长、独立协议台不泄露进生产，以及真实集群能力查询。
