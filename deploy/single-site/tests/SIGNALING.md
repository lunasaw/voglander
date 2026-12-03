# GB28181 信令回归（隔离单站点）

使用全新的本地 SQLite、Redis、ZLMediaKit 和普通单站点应用。只在
`VOG_SIMULATOR=true` 的回环实例上用 `seed-simulator.sh` 初始化设备，
不要指向生产设备或现有数据库。平台日志需保留 `SIP_MSG_TRACE`（默认已输出）。
运行时通过环境提供隔离管理员口令，不要将原始 SIP 日志或口令附在公开 PR。

```bash
python3 deploy/single-site/tests/signaling-acceptance.py \
  --log /path/to/isolated-backend.log \
  --output /path/to/signaling-result.json \
  --bye-timeout 72
```

在**隔离 JVM**启动时设置
`-Dgateway.gb28181.subscription.default-expires=60`
和 `-Dgateway.gb28181.subscription.refresh-interval-ms=1000`，
再为测试加上 `--expect-refresh`，可缩短观察同设备续订的时间。
不使用此开关时，原生续订标为未覆盖，不会用单元测试冒充 SIP 验收。

- 设备发起的 REGISTER、心跳、目录、设备信息、告警和注销，检查平台实际看到的业务事件。
- 平台发起的查询要求平台收到实际 SIP 业务回包。控制检查 Lab 模拟器实际收到的内容、序号及可以验证的模拟状态（如 PTZ 转向与停止）；不假设某台真实摄像头支持或执行该动作。
- 媒体 INVITE 要确认应答与同一个 Call-ID 的 ACK。回放 INFO 验证到达模拟设备，不代表画面实际暂停/定位/倍速。停止 HTTP 接口和设备收到 BYE 分开判定。
- `pass` 表示达到该行所列证据要求；`unit_only`、`unverified`、`unsupported` 和 `blocked` 均不表示通过。退出码 1 有执行失败或阻塞，2 有不完整覆盖，0 才是所有列入矩阵项都满足证据要求。
