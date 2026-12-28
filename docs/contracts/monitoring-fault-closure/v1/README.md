# Voglander 系统监控指标契约 V1.0

状态：`frozen`

日期：2026-12-28

适用仓库：`voglander`、`vue-vben-admin/apps/web-antd`

设计说明：[`docs/superpowers/specs/2026-12-28-system-monitoring-fault-closure-design.md`](../../../superpowers/specs/2026-12-28-system-monitoring-fault-closure-design.md)

> 本文记录已冻结的首版指标契约。第一版只负责指标采集、快照保存、聚合读取和页面展示。故障事件、历史复盘、修复方案、修复执行和恢复验证不属于本版接口。

## 00. 规范性约定

- 版本标识为 `monitoring-metrics-v1.0`。
- HTTP 使用现有 Voglander `AjaxResult` 包装，成功响应包含 `code`、`msg`、`data`。
- 时间字段统一使用 Unix 毫秒 `int64`。
- 空集合使用空数组，缺失单值使用 `null`。
- 数据状态使用 `FRESH`、`PARTIAL`、`STALE`、`UNKNOWN` 和 `UNAVAILABLE`。
- 缺失指标不得编码为零。
- 采样写入由后台采样器完成，不提供面向浏览器的写入接口。
- 既有设备、事件、告警、媒体节点、ZLM、SIP 设置和任务接口的路径、方法、参数、响应、权限和错误语义保持不变。
- 第一版不定义故障状态、复盘状态、执行状态和验证结果。

## 01. 共享枚举

### 数据状态

```text
FRESH
PARTIAL
STALE
UNKNOWN
UNAVAILABLE
```

### 指标值类型

```text
NUMBER
PERCENT
COUNT
STATUS
```

`STATUS` 仅用于展示可用性状态，具体状态文本由指标定义固定，前端不得自行推断。

### 指标来源

来源使用稳定的小写键，例如 `database`、`redis`、`zlm`、`device`、`channel`、`alarm`、`event` 和 `service`。SIP 事务量、超时和耗时在找到稳定数据源前不列入首版指标目录。

## 02. 通用响应字段

所有新增读取接口的 `data` 对象可以包含以下字段。

| 字段 | 类型 | 说明 |
| --- | --- | --- |
| `schemaVersion` | string | 契约版本，当前为 `1` |
| `observedAt` | int64 | 聚合结果生成时间 |
| `freshness` | object | 总体数据状态 |
| `sources` | array | 来源状态、观测时间、延迟和原因 |

`freshness` 结构如下。

```json
{
  "state": "PARTIAL",
  "dataAt": 1766900000000,
  "delayMs": 1500
}
```

来源结构如下。

```json
{
  "source": "zlm",
  "state": "FRESH",
  "observedAt": 1766900000000,
  "delayMs": 400,
  "reason": null
}
```

## 03. 系统级指标总览

### `GET /api/v1/monitoring/dashboard`

权限：`Monitoring:View`。

查询参数如下。

| 参数 | 类型 | 必填 | 说明 |
| --- | --- | --- | --- |
| `from` | int64 | 否 | 趋势起点，包含 |
| `to` | int64 | 否 | 趋势终点，不包含 |
| `range` | string | 否 | `15m`、`1h`、`6h`、`24h`、`7d`，与 `from/to` 二选一 |
| `scope` | string | 否 | `SYSTEM`、`DEVICE`、`CHANNEL`、`NODE`、`SERVICE` |
| `deviceId` | string | 否 | 设备筛选 |
| `channelId` | string | 否 | 通道筛选 |
| `nodeId` | string | 否 | 媒体节点筛选 |
| `metricKeys` | string | 否 | 逗号分隔的指标键 |
| `include` | string | 否 | `summary,trends,sources`，默认全部返回 |

响应 `data` 结构如下。

```json
{
  "schemaVersion": "1",
  "observedAt": 1766900000000,
  "freshness": {
    "state": "FRESH",
    "dataAt": 1766900000000,
    "delayMs": 400
  },
  "sources": [],
  "metrics": [
    {
      "metricKey": "device.online_rate",
      "displayName": "设备在线率",
      "valueType": "PERCENT",
      "unit": "%",
      "value": 98.0,
      "state": "FRESH",
      "observedAt": 1766900000000,
      "delayMs": 400,
      "source": "device",
      "dimensions": {
        "scope": "SYSTEM"
      },
      "reason": null
    }
  ],
  "trends": [
    {
      "metricKey": "device.online_rate",
      "points": [
        {
          "value": 98.0,
          "observedAt": 1766899940000,
          "state": "FRESH"
        }
      ]
    }
  ]
}
```

规则如下。

- 默认实时指标读取最近快照，默认趋势范围为 24 小时。
- 数据源部分失败时返回 HTTP 200，`freshness.state` 使用 `PARTIAL`，受影响指标使用 `UNKNOWN` 或 `UNAVAILABLE`。
- 聚合读取依赖不可用时返回 HTTP 503。没有历史快照时仍返回 HTTP 200，并使用 `UNKNOWN` 和 `null`。
- `from/to` 非法、范围超过上限或 `metricKeys` 不受支持时返回 HTTP 400。
- 当前用户无权访问筛选资源时返回 HTTP 403，不返回资源存在性细节。
- 读取接口不得因为页面刷新而追加写入快照。

## 04. 指标快照查询

### `GET /api/v1/monitoring/metrics/{metricKey}/snapshots`

权限：`Monitoring:View`。

查询参数如下。

| 参数 | 类型 | 必填 | 说明 |
| --- | --- | --- | --- |
| `from` | int64 | 否 | 查询起点，默认使用 `range` |
| `to` | int64 | 否 | 查询终点，不包含 |
| `range` | string | 否 | `15m`、`1h`、`6h`、`24h`、`7d` |
| `scope` | string | 否 | 资源范围 |
| `deviceId` | string | 否 | 设备筛选 |
| `channelId` | string | 否 | 通道筛选 |
| `nodeId` | string | 否 | 节点筛选 |
| `page` | int | 否 | 从 1 开始，默认 1 |
| `size` | int | 否 | 默认 200，最大值 500 |

响应 `data` 包含 `metric`、`items`、`page`、`size`、`total`、`observedAt` 和 `freshness`。`items` 按 `observedAt` 升序返回，每项包含 `value`、`state`、`observedAt`、`delayMs`、`source`、`dimensions` 和 `reason`。

## 05. 指标目录和首版来源

首版只实现已经能从当前代码或现有表可靠读取的指标。

| 指标键 | 类型 | 来源 | 说明 |
| --- | --- | --- | --- |
| `device.online_rate` | `PERCENT` | `device` | 设备在线数除以设备总数 |
| `device.online_count` | `COUNT` | `device` | 当前在线设备数 |
| `channel.online_rate` | `PERCENT` | `channel` | 通道在线数除以通道总数 |
| `media.session_count` | `COUNT` | `zlm` 或媒体会话表 | 当前媒体会话数 |
| `zlm.node_health_rate` | `PERCENT` | `zlm` | 心跳新鲜节点数除以启用节点数 |
| `alarm.open_count` | `COUNT` | `alarm` | 未确认告警数 |
| `alarm.critical_count` | `COUNT` | `alarm` | 按冻结映射归一化后的严重告警数 |
| `event.recent_count` | `COUNT` | `event` | 时间范围内的设备事件数 |

数据库、Redis 和服务启动探针保留在 `sources` 中，用于表达来源可用性。它们没有稳定的数值含义时不伪装成普通数值指标。当前采样器无法读取的来源保持 `UNKNOWN`，不伪装成数值指标。

## 06. 错误映射

| 场景 | HTTP | 要求 |
| --- | --- | --- |
| 参数错误 | 400 | 返回字段级原因 |
| 未登录 | 401 | 不返回业务数据 |
| 无权限 | 403 | 不泄漏资源存在性 |
| 指标不存在 | 404 | 不返回其他指标内容 |
| 来源部分失败 | 200 | 返回 `PARTIAL` 并标记受影响指标 |
| 聚合服务不可用 | 503 | 返回可重试提示 |
| 刷新过频 | 429 | 返回重试时间 |

业务码和错误体字段必须在 Apifox 和后端错误码表中固定，前端不得猜测字符串。

## 07. 权限和敏感信息

首版新增权限只有 `Monitoring:View`。页面继续使用 `/analytics` 和 `Analytics` Page-ID。后端在聚合前校验当前用户对筛选资源的可见范围，前端隐藏字段不能承担安全边界。

指标响应不得包含 SIP 口令、凭据、Cookie、JWT、原始日志正文或内部授权判断。

## 08. Apifox 交接和冻结要求

完成以下事项后，才能把状态从 `proposed_not_frozen` 改为 `frozen`。

1. 在 Voglander Apifox 项目中创建总览和快照查询接口。
2. 补齐成功、空数据、部分来源失败、过期、未知数据、未登录、无权限、参数错误、指标不存在和聚合不可用场景。
3. 固定指标目录、时间范围、分页、空值、错误码、来源状态和首版权限。
4. 导出脱敏项目文件和 Mock 清单。
5. 执行前端 `pnpm apifox:freeze` 和 `pnpm apifox:import`。
6. 在后端安装同版共享契约。
7. 记录 `exportSha256`、`contract.json` 的 `sha256` 和锁版本。
8. 通过跨仓契约一致性检查。

## 09. 冻结记录

- Apifox 项目：`6629203`。分支：`6336767`。文件夹：`系统监控指标`（`102595842`）。
- 总览接口：`552681958`。快照接口：`552681968`。
- 冻结版本：`vog-shared-23b43afa61dae548`。
- Apifox 原始导出 SHA-256：`05ff3fc5ccf4cdc6a398b79734d46a328bdb5fd8bc76537df03e88137435ebc7`。
- 双仓 `contract.json` SHA-256：`24724605d76457e4283ae8ea9fdd264c8303cb3d0dfc2203a6e191a6de808f30`。
- 双仓 `lock.json` 中记录的契约 SHA-256：`24724605d76457e4283ae8ea9fdd264c8303cb3d0dfc2203a6e191a6de808f30`。
- 采样周期 15 秒，新鲜度 SLA 45 秒，趋势最长 7 天，保留 7 天，每小时清理一次。
- 聚合读取缓存 TTL 为 15 秒，单指标快照查询缓存 TTL 为 30 秒，采样成功或清理后失效。
- 权限为 `Monitoring:View`。角色权限可通过后端活动角色权限校验，资源筛选沿用现有可见范围。
- 当前采样锁为单实例进程内互斥。多实例分布式调度锁留待后续部署约束确认，不能把本版当作多实例去重保证。
- SIP 事务类指标继续延后。
