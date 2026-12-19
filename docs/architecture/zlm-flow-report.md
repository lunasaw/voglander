# ZLM 节点流量统计

`POST /index/hook/on_flow_report` 仍由现有 ZLM SDK 接收，保持原来的异步应答、绑定错误与权限规则。统计默认关闭。开关关闭时不查节点、不注册流量指标。无论开关状态，这个回调进入 SDK 分发日志前都会移除原始内容，绑定失败日志也省略字段值。

## 开启与回退

在已有 Hook 配置的部署上，用实际受管节点的 `server_id` 替换下面的示例并重启应用。沿用原有的 Actuator 访问控制和暴露范围。该回调沿用匿名入口，须在部署边界限制可信上报来源。节点映射只负责归类，无法认证发送者。

```yaml
voglander:
  zlm:
    flow-report:
      enabled: true
      nodes:
        - server-id: media-server-01
          alias: north
```

- 仅显式设为 `true` 时启用。最多配置 64 个节点，按区分大小写的完整 ID 匹配。ID 不得为空白，长度上限 64。别名只用无业务标识的短名称，格式为 `[a-z][a-z0-9_-]{0,31}`。节点 ID 和别名均不能重复，别名也不能与任一配置的节点 ID 相同。
- 名单缺失、超限、别名不合法或归属冲突时整份名单失效。已成功绑定的回调只累计 `configuration` 拒收数。对匹配的节点，每份报告都通过 MediaNodeManager 复核登记 ID、节点启用和 Hook 启用状态。未命中名单的请求不会触发节点查询。
- 回退时删除新增配置或将 `enabled` 设为 `false` 并重启。无新表、历史数据转换、凭据配置或会话变更。

## 读数

现有 `GET /actuator/metrics` 可以列出本进程已经登记的指标。按节点和方向查询的示例为 `GET /actuator/metrics/zlm.flow.bytes?tag=media_node:north&tag=direction:down`。应用原有的 `node-id` 标识后端实例，`media_node` 使用上面的媒体节点别名。`player=true` 表示播放下行 `down`，`false` 表示推流上行 `up`。

| 指标 | 新增标签 | 统计口径 |
| --- | --- | --- |
| `zlm.flow.reports` | `media_node`、`direction` | 有效报告份数，包含零字节或零时长 |
| `zlm.flow.bytes` | 同上 | 累计字节 |
| `zlm.flow.seconds` | 同上 | 各份报告的时长之和，单位秒 |
| `zlm.flow.rejected` | `reason` | SDK 成功绑定后无法计入有效流量的报告份数 |

`reason` 仅限 `configuration`（名单无效）、`invalid`（字段缺失、类型不符、负值或超出统计读取上限）、`unknown_node`（名单外）、`node_unavailable`（登记不符或禁用）、`lookup_failed`（查询异常）。每个实例最多新增 64 × 2 × 3 + 5 个计数器。指标注册故障只留固定提示，后续请求继续处理。

## 边界

- 只统计可核实的原始 JSON 类型。统计最多检查 64 KiB，超限仍将原始输入交给原转换器。SDK 1.0.12 的单份流量和时长为有符号 `int`，可计范围为 0 至 2147483647。绑定失败保留原始错误响应，不派发报告，也不增加拒收数。
- 同一报告重发逐份累计，异步处理完成后才能看见读数。Micrometer 计数按进程存活，累计可超过单份上限，超大累计值受浮点精度限制。重启后归零。统计仅用于观测，不计费、不留存客户端或流明细。
- [选测清单](../../.github/backend-tests/436.json) 使用来自 Apifox 的两组脱敏原始请求字符串，按场景步骤顺序回放。[导出与校验](../../scripts/backend-regression/test_issue_436.py) 保留源与产物摘要。变更样例时先在 Apifox 修订并回读。
