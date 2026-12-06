# Voglander · 组合候选验收（阶段版）

**以下为提交前的本地回归；不能替代本 PR 对应提交的配对 CI，尚未合并和发布。** 本轮使用同一份只读 JAR，把 #123 `fe06f61a7b6e74f761dbc268c39d81e5912fe8ee` 上的三部分修改一起复验：手动预览租约、原生 GB 录像起播和同会话控制。所有设备都是授权的回环合成夹具。

| 项目 | 状态 | 证据 |
|---|---|---|
| 两级原生 GB 录像起播 | 通过（模拟） | 正确映射通道与两段时间窗，上级分别解码红／蓝；空窗拒绝，双端 RTP 释放。 |
| 两级原生 GB 同会话控制 | 通过（模拟协议与设备状态） | 设备收到暂停、继续、跳到 7 秒、2× 四项，同一通道的第二个回放会话不受影响。暂停和继续由夹具停止和恢复 RTP；跳转与倍速由夹具更新并确认目标值，本轮没有测真实录像的定位精度或帧率变化。 |
| 控制失败处理 | 通过（模拟） | 设备拒绝的 4× 原样报告 SIP 488；故意不应答的 6× 返回 SIP 504。两种失败后同一会话仍可操作。 |
| ONVIF Profile G 经 GB 起播 | 通过（模拟） | 三个独立时间窗上级分别解出红、绿、蓝；空窗不退回直播，3 次 TEARDOWN。 |
| ONVIF 同会话控制 | 明确不支持，不是假成功 | 请求暂停返回 SIP 501，原回放不受影响；不是暂停或拖动能力通过。 |
| 多中心候选手动预览 | 通过（回环 SQLite） | 下级 JVM 退出、重启后两路媒体和租约仍在。确认关流约 21 秒后释放名额；新预览解码 3 帧。节点无法确认时未回收活流。级联／录像其他类型租约不在此回归范围。 |
| 定向 JUnit | 通过 | 28 项通过，无失败、错误或跳过。 |
| 精确配对发布 CI | 未通过整体验收门槛 | #122 `772e3ea` 的既有配对测试仍失败，#123 `fe06f61` 已有的通过不是本地组合候选；#42 仍为草稿。 |
| 真实设备、跨机房／TURN、生产画质与小时级压力 | 未验证 | 没有授权测试环境或硬件证据；之前 16 FLV / 24 WebRTC 分轮 3 分钟测试仅覆盖回环模拟。 |

## 本轮为什么不再假成功

下级用已认证上级、实际 SIP 对话的 Call-ID 和双端标签、原始绑定及现行映射定位录像会话，不再按通道猜测。向设备发送 INFO 必须复用已经确认的下行对话；上层等对应最终响应，拒绝和超时不冒充成功。在已确证的同一对话内允许同一验证 IP 的不同 SIP 监听点，不放宽建会话的地址／端口检查。避免通用 SDK 的 INFO 自动 200，也防止现有 SDK 把受控 INFO 的拒绝当作失败 INVITE 而删除播放对话。其他 SIP 流量沿用原监听器。

## 复跑

从本 PR 的代码构建；原验收基线为 `fe06f61a7b6e74f761dbc268c39d81e5912fe8ee` 加本 PR 的生产补丁。JDK 17，按 `scripts/cascade-e2e/README.md` 设置 ZLMediaKit、Redis、FFmpeg、ONVIF Server 0.1.2 和 GStreamer。复跑应拷贝构建后的 JAR 到独立只读路径并设 `VOG_JAR`，不要边跑边覆写。否则懒加载会读到不一致的文件，产生非产品的 ClassNotFoundError；该预跑已废弃，没有计入证据。

```bash
mvn -pl voglander-web -am package \
  -Dtest=GbDeviceCommandServicePlaybackTest,CascadeMediaInviteListenerTest,RegionalPreviewRecoveryTest,RegionalMediaHealthTest,RegionalMediaAdmissionsTest,RegionalMediaPlannerTest \
  -Dsurefire.failIfNoSpecifiedTests=false -DfailIfNoTests=false -Dmaven.javadoc.skip=true
TZ=UTC CASCADE_VALIDATE_ARCHIVE_WINDOW=true CASCADE_VALIDATE_ARCHIVE_INFO=true \
  bash scripts/cascade-e2e/two-voglander.sh
```

- ONVIF：同一 JAR，按仓库设置 Profile G 的 worker/fixture，并加 `CASCADE_VALIDATE_ONVIF_INFO_REJECTION=true CASCADE_PROFILEG_VERIFY=true`。
- 租约：另起一份 `fe06f61a7b6e74f761dbc268c39d81e5912fe8ee` 夹具目录，用 `git apply --unidiff-zero` 应用本目录 `isolated-lease-fixture.patch`，其 `VOG_JAR` 仍指向这份组合候选只读 JAR，运行 `CASCADE_OWNER_KILL_VERIFY=true bash scripts/cascade-e2e/two-voglander.sh`。
- 若隔离容器禁用 Mockito 自附加，本轮仅在构建输出目录以 `mock-maker-subclass` 跑这 6 组定向测试，没有改仓库配置。脱敏原始结果和 JAR 哈希随附，无生产凭据。
