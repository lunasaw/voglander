# D4 和 Voglander 本机联调

适用于已部署的 macOS Apple Silicon 联调工作站。启动器沿用模拟器状态、Voglander SQLite 数据和内置 ZLMediaKit。登录口令和国标口令由原应用管理。请在 Voglander 仓库的上一级工作区目录运行以下命令。

```sh
python3 -B voglander/scripts/gb-local.py start
python3 -B voglander/scripts/gb-local.py status
```

`start` 只启动尚未监听的服务。正常开机后执行一次即可，无需重新打包。

## 从注册到看画面

1. 打开[云台球机 D4](http://127.0.0.1:19090/devices?sceneId=S4&deviceId=D4&channelId=C1)。确认场景 S4、上级 P5 和状态「已注册」。需要主动重发时，在设备页点「发送注册」。平台重启中断 TCP 时，模拟器会逐次延长重连间隔，最长 15 秒。手动注销后需显式发送注册。
2. 打开 [Voglander 设备列表](http://127.0.0.1:19666/device/list)。登录后查「云台球机-D4」，点通道数 1，在 C1 点「实时点播」。检查画面持续变化。录像为合成素材，设备录像检索窗口为 2026-12-23 08:00:00 至 08:05:00。
3. 从模拟器设备页点「协议调试」，或打开[已选 C1 的实验室](http://127.0.0.1:19090/lab?sceneId=S4&deviceId=D4&channelId=C1&protocol=GB28181&role=GB_DEVICE&peerId=P5&controllerPeerId=P5)。点「触发报警」后，在[事件中心](http://127.0.0.1:19666/device/events)核对新收到的移动侦测、设备名称及通道。断流测试结束时点恢复，再关闭播放器释放会话。

从其他内网机器打开页面时，将以上链接的 `127.0.0.1` 换成工作站当前的私网 IPv4。模拟器和平台部署在同一台机器，P5 目标保留 `127.0.0.1:19060`。换浏览器来源后，Voglander 需要独立登录。

## 启动、重启和检查

[启动脚本](../../scripts/gb-local.py)核对 PID、HTTP 健康、主进程和两套 MediaServer 的实际 TCP 监听及未连接 UDP 端口。发现缺失端口或越界监听会返回非零退出码。

```sh
python3 -B voglander/scripts/gb-local.py restart sim
python3 -B voglander/scripts/gb-local.py restart all
```

可以对 `vog`、`sim`、`web` 分别操作。重启会中断所选服务的会话，先关播放器。停止前会校验 PID、端口和进程工作目录。端口已被其他进程占用时，检查占用进程，不自动换端口。

- 后端使用 `voglander/.gb-local/voglander.jar`，工作目录为 `voglander/`，沿用 `app.db` 和已保存的 SIP 设置。该运行目录不受 Maven clean 影响，已从 Git 排除。目录存在时，`bash voglander/restart.sh` 等价于 `python3 -B voglander/scripts/gb-local.py restart vog`，只重启已安装的联调包。其他未启用联调的检出保留常规构建流程。
- 模拟器读取 `device-simulator/examples/gb-local.env`，使用 `~/tmp/device-simulator-releases/current` 和 `~/tmp/device-simulator/state-latest`，恢复 S2、S3、S4。使用 Zulu 17，其他 Java 17 安装目录可通过 `GB_JAVA_HOME` 指定。启动前会比对模拟器预设与端口表。
- 管理端使用 `.worktrees/embedded-zlm/vue-vben-admin/apps/web-antd` 已安装的开发环境，由 `.env.development` 与 `vite.config.ts` 固定入口和代理。请保留该工作树及其 Node 依赖。

脚本默认读取 `ipconfig getifaddr en0`，将本机私网地址用于模拟器的第二个控制台入口和 Voglander 内置媒体节点的 WebRTC 地址。网卡或 DHCP 地址变化后重新启动。换网卡可执行 `GB_LAN_INTERFACE=en1 python3 -B voglander/scripts/gb-local.py restart all`。没有合适私网地址时，模拟器控制台和 Voglander 内置媒体节点使用回环地址，平台 HTTP 和 SIP 仍监听所有网卡。

| 进程 | 端口与用途 |
| --- | --- |
| Voglander | 19818 HTTP，19060 SIP 注册与国标服务，19061 SIP 客户端，SIP 均支持 UDP 和 TCP |
| 管理前端 | 19666 HTTP，/api 转发至 127.0.0.1:19818，端口占用时停止启动 |
| 模拟器 | 19090 HTTP，20100–20999 设备与对端，33100–33163 RTP/RTCP，D4 的 TCP 源端口为 20371 |
| Voglander 内置媒体节点 | 21000 RTP，21935 RTMP，28000 WebRTC UDP/TCP，28082 HTTP，28554 RTSP，32000–32063 动态 RTP |
| 模拟器内置媒体节点 | 29190 HTTP，29191 RTP，33000–33063 动态 RTP |

这些范围约束联调应用的本地监听和指定的媒体分配。系统为普通外连分配的临时源端口、其他应用与远端服务不在检查范围。该部署保留平台登录、SIP 认证、设备事件授权、模拟器同源检查和媒体管理接口的本机限制。仅用于受信任的内网。

## 排查和恢复

- **设备在线但看不到通道**。在设备详情里点「查询目录」，收到目录回包后会刷新点播和云台共用的通道。页面查询失败时可点「重新加载通道」。确认 P5 与平台的国标编码、鉴权和 SIP 端口一致。Voglander 的已保存国标配置优先于命令行，服务端口应为 19060。确认后端使用下方联调构建，检查同一 IP 上的注册服务和命令客户端是否选对发包端口。
- **只有报警应答，没有事件**。事件接入使用站点 `voglander-local` 和同一条 TCP 连接。保持 D4 绑定 P5、固定源端口及 C1 映射。设备身份变更后，按平台维护命令预览并核对映射和设备级读授权，确认变更后才应用。保留旧身份对应的历史记录。
- **点播已有流但没有首帧**。通道页用 WebRTC，先查 28000 的 UDP 和 TCP，检查通告的私网地址是否仍属于本机。设备详情用 HTTP-FLV，内网模式下返回的地址应指向工作站的私网 IP 和 28082 端口。两条路径需要分别验证。
- **回退**。更换前先保存正在使用的联调包、配置、场景和数据库。回退时优先恢复程序和配置，单独确认是否需要还原会覆盖新数据的备份。要退出联调模式，请先正常停服，再将 `voglander/.gb-local` 移至仓库外备份。

## 复现后端包

[构建脚本](../../scripts/build-gb-local.sh)从 Git 对象中读取以下三个已验证的 Java 版本。脚本按共同祖先提取内置媒体分支的差异，在临时目录应用到后端版本。无需切换分支或保留第二个后端工作树。若要更新源码版本，请同步检查脚本中的三个提交引用，重新验证。

| 仓库与分支 | 本次代码版本 |
| --- | --- |
| sip-proxy · dev | `85707dae2a1d8ebbd9a1bee2f966595ae709d813` |
| voglander · dev | `cac9403548e8ca115683d0d6abb9336e86ba3b5f` |
| voglander · feat/embedded-zlm-switch | `bf790349490cd91dd90b110a67fbdccf81be8689` |
| device-simulator · feat/embedded-zlm-mediaserver | `06de4402a311c51454be7343220cbc5f0e48ac47` |
| vue-vben-admin · feat/embedded-zlm | `9fd1715e4d8b17cd6838a9885e3fb540740aca07` |

构建依赖本机已缓存的 Maven 依赖、上述 Git 对象和已安装包内的 macOS MediaServer。首次安装可用 `GB_ZLM_BINARY` 指定与发布清单校验值一致的二进制。构建会安装本地 `sip-common` 快照，仅打包并打印候选文件校验值，保留运行包和数据库。

```sh
bash voglander/scripts/build-gb-local.sh
```

默认输出到 `~/tmp/voglander-gb/`。也可传入一个尚不存在的目标文件路径。首次安装时，先创建权限为 0700 的 `voglander/.gb-local` 目录，再将校验后的候选包放到 `voglander/.gb-local/voglander.jar`，文件权限设为 0600。更新时在同一目录准备新文件并原子替换，执行 `python3 -B voglander/scripts/gb-local.py restart vog` 后核对注册、通道、点播和事件。

## 2026-12-27 本机验证记录

- 按固定提交离线重建后端，逐项比对 1,977 个应用类、SIP 类与关键资源，均与联调包一致。运行 `python3 -B voglander/scripts/test_gb_local.py` 的 4 项离线检查，覆盖启动参数、预设冲突、额外监听和进程归属。
- 通过 `restart all` 重启后端、模拟器和管理端，核对三个应用和两个媒体节点的端口。本机通过回环与私网地址分别检查模拟器设备页、协议实验室、平台设备列表、代理和后端健康检查，均返回 HTTP 200。通过 `bash voglander/restart.sh` 单独重启后端后 D4 再次注册，随后执行 `start` 未重启已运行的服务。
- 在 S4 通过 D4 设备页主动注册，平台收到设备信息和目录。单独重启平台后，模拟器进程保持运行，D4 由原端口自动重新注册，心跳继续更新。设备、通道的当前注册身份和事件读授权未变化。关闭自动重连及手动注销的行为另用隔离测试验证。
- 浏览器在本机回环和工作站私网地址打开页面。设备详情查询目录后选中 C1，点播时浏览器解码 160×96 的模拟画面。通道页验证了 WebRTC 首帧、模拟断流与恢复、设备录像检索及定位。FFmpeg 通过实际返回的内网 HTTP-FLV 地址读取不同视频帧。关闭后活动播放会话归零。
- 自动重连后，从模拟器触发的移动侦测在事件中心可见，来源为 D4 / C1。联调产生的测试事件保留在本机。
- Java 按影响范围执行 SIP 发包与事务、设备信息回填、内置媒体、模拟器监听与分配、GB 通道、TCP 重连和隔离控制台用例。模拟器前端选测 18 项，设备操作面板单测 31 项，云台和命令面板单测 24 项，两个前端的类型检查和构建通过。
- 管理前端复用冻结的接口输入。`pnpm test:pages DeviceList` 覆盖桌面和窄屏共 20 项。PtzControl 与 DeviceCommandPanel 各有 6 项独立组件回放。DeviceOperations 未单独登记组件回放，由其单测、整页回放及本机实际点播覆盖。未执行全站回归、另一台内网主机验证或生产验收。
