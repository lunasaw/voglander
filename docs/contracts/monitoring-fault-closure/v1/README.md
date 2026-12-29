# Voglander 系统级监控与故障闭环契约 V1.0

状态：`proposed_not_frozen`
日期：2026-12-28
适用仓库：`voglander`、`vue-vben-admin/apps/web-antd`
设计说明：[`docs/superpowers/specs/2026-12-28-system-monitoring-fault-closure-design.md`](../../../superpowers/specs/2026-12-28-system-monitoring-fault-closure-design.md)

> 本文是 Apifox 冻结前的规范草案。它定义领域边界、字段语义、状态、权限和错误场景，不能替代 Apifox 项目中的正式接口、Mock、共享快照或 SHA-256 锁。未完成 Apifox 评审和双仓同版快照安装前，不得开始依赖这些新增接口的业务实现。

## 00. 规范性约定

- 版本标识为 `monitoring-fault-closure-v1.0`。
- HTTP 使用现有 Voglander `AjaxResult` 包装，成功响应包含 `code`、`msg`、`data`，失败响应包含 `code` 和 `msg`。
- 时间字段统一使用 Unix 毫秒 `int64`。
- 空集合使用空数组，缺失的单值使用 `null`，未知状态使用明确的 `UNKNOWN`。
- 数据部分缺失不能编码为零，必须返回 `PARTIAL`、`STALE` 或 `UNAVAILABLE`。
- 既有设备、事件、告警、媒体节点、ZLM、SIP 设置和任务接口的路径、方法、参数、响应、权限和错误语义保持不变。
- 所有新增写接口要求服务端权限校验、审计记录和幂等或版本冲突保护。
- 故障事实、历史复盘、修复建议、执行结果和验证结果必须使用不同对象和不同状态。

## 01. 共享枚举

### 数据状态

```text
FRESH
PARTIAL
STALE
UNKNOWN
UNAVAILABLE
```

### 故障状态

```text
DETECTED
REPLAY_LINKED
GUIDANCE_READY
EXECUTING
VERIFIED_RECOVERED
FAILED
NO_MATCH
```

### 修复执行状态

```text
PENDING
RUNNING
SUCCEEDED
FAILED
CANCELLED
RETRY_WAIT
```

### 验证结果

```text
VERIFIED_RECOVERED
NOT_RECOVERED
UNKNOWN
```

### 严重级别

```text
INFO
WARNING
ERROR
CRITICAL
```

现有 `alarmLevel` 到标准严重级别的映射必须在 Apifox 评审时固定，不能由前端自行解释。

## 02. 通用响应字段

所有新增接口的 `data` 对象可以包含：

| 字段 | 类型 | 说明 |
| --- | --- | --- |
| `schemaVersion` | string | 契约版本，当前为 `1` |
| `observedAt` | int64 | 聚合结果生成时间 |
| `freshness` | object | 总体数据新鲜度 |
| `sources` | array | 各数据源状态和最后观测时间 |

`freshness` 结构：

```json
{
  "state": "PARTIAL",
  "dataAt": 1766900000000,
  "delayMs": 1500,
  "sources": [
    {
      "source": "zlm",
      "state": "FRESH",
      "observedAt": 1766900000000,
      "delayMs": 400,
      "reason": null
    }
  ]
}
```

## 02.1 接口横向约束

| 接口 | 请求和时间范围 | 刷新策略 | 权限 | 空值和延迟 | 错误和版本 | 钻取 |
| --- | --- | --- | --- | --- | --- | --- |
| 监控总览 | `from/to` 或 `range`，过滤条件可选 | 摘要建议 15 秒，趋势建议 30 秒 | `Monitoring:View`，敏感字段增加 `Monitoring:Sensitive:View` | 指标缺失返回 `UNKNOWN`，每个来源带 `observedAt` | 400、429、503，响应带 `schemaVersion` | 支持到设备、通道、节点、告警和故障 |
| 故障详情 | 路径 `faultEventId`，证据沿用原始时间 | 打开时请求，失败后手动重试 | `Monitoring:Fault:View` | 证据为空返回空数组，故障带 `detectedAt` 和 `observedAt` | 401、403、404、503，字段只追加 | 支持到告警、事件、指标、复盘和执行记录 |
| 复盘搜索 | 现象、告警、指标、模块、资源、版本、环境、时间和分页 | 用户提交筛选时请求，不自动高频刷新 | `Monitoring:Fault:View` | 没有匹配返回空数组和 `NO_MATCH` 语义 | 400、401、403、503，响应带 `schemaVersion` | 支持从故障详情带条件进入复盘索引 |
| 创建待复盘事件 | JSON 证据快照，时间取证据中的 `observedAt` | 仅用户提交 | `Monitoring:Fault:Create` | 证据字段允许空数组，缺失待补内容保留 `null` | 400、403、409，写入后返回事件版本 | 支持回到新建故障详情 |
| 修复执行 | 方案、目标、幂等键、故障版本和确认信息 | 仅用户确认后执行 | `Monitoring:Remediation:Execute` | 没有可执行方案返回明确原因，不假装已执行 | 400、403、409、503，返回执行版本 | 支持到任务和审计时间线 |
| 执行状态 | 路径 `faultEventId` 和 `executionId` | 执行中建议 3 秒轮询，完成后停止 | `Monitoring:Fault:View` | 未产生输出返回空摘要，状态带最后观测时间 | 401、403、404、503，字段只追加 | 支持到任务执行详情 |
| 恢复验证 | 检查项、实际值、证据和验证结果 | 仅用户提交，提交后重新读取故障详情 | `Monitoring:Verification:Submit` | 检查项为空时返回参数错误，单项实际值可为 `null` | 400、403、409、503，返回故障新版本 | 支持回到故障详情和处理时间线 |

所有接口都必须保留服务端返回的延迟和完整性状态。`schemaVersion` 采用向后兼容的追加策略，删除字段或改变枚举含义必须升级契约版本。

## 03. 系统级聚合总览

### `GET /api/v1/monitoring/dashboard`

权限：`Monitoring:View`。需要敏感字段时额外校验 `Monitoring:Sensitive:View`。

查询参数：

| 参数 | 类型 | 必填 | 说明 |
| --- | --- | --- | --- |
| `from` | int64 | 否 | 趋势起点，包含 |
| `to` | int64 | 否 | 趋势终点，不包含 |
| `range` | string | 否 | `15m`、`1h`、`6h`、`24h`、`7d`，与 `from/to` 二选一 |
| `scope` | string | 否 | `SYSTEM`、`DEVICE`、`CHANNEL`、`NODE`、`SERVICE` |
| `severity` | string | 否 | 严重级别过滤 |
| `status` | string | 否 | 异常或告警状态过滤 |
| `deviceId` | string | 否 | 设备过滤 |
| `channelId` | string | 否 | 通道过滤 |
| `nodeId` | string | 否 | 媒体节点过滤 |
| `include` | string | 否 | 逗号分隔的 `summary,runtime,trends,anomalies,alerts,timeline` |

响应 `data`：

```json
{
  "schemaVersion": "1",
  "observedAt": 1766900000000,
  "freshness": {},
  "health": {
    "state": "DEGRADED",
    "anomalyCount": 2,
    "criticalAlertCount": 1,
    "affectedResourceCount": 17
  },
  "runtime": {
    "devices": {
      "online": 980,
      "offline": 20,
      "total": 1000,
      "onlineRate": 0.98,
      "state": "FRESH",
      "observedAt": 1766900000000
    },
    "channels": {},
    "sip": {},
    "mediaSessions": {},
    "zlmNodes": {},
    "services": {}
  },
  "metrics": [],
  "trends": [],
  "anomalies": [],
  "alerts": {
    "total": 0,
    "items": []
  },
  "drilldowns": {
    "devices": {},
    "channels": {},
    "nodes": {},
    "alerts": {},
    "faultEvents": {}
  }
}
```

规则：

- 未配置或无法读取的指标返回 `value: null`、`state: UNKNOWN` 和 `reason`。
- 只读聚合接口可以在数据源部分失败时返回 HTTP 200，但必须标识 `PARTIAL`。
- 聚合服务整体不可用时返回 HTTP 503。
- `from/to` 非法、范围超过上限时返回 HTTP 400。
- 默认实时状态使用当前快照，默认趋势范围为 24 小时。
- 建议摘要每 15 秒刷新，趋势每 30 秒刷新。最终刷新间隔由 Apifox 描述和前端交互确认共同固定。

## 04. 故障详情

### `GET /api/v1/monitoring/fault-events/{faultEventId}`

权限：`Monitoring:Fault:View`。

响应 `data`：

```json
{
  "schemaVersion": "1",
  "faultEvent": {
    "id": "fault-001",
    "title": "ZLM 节点心跳中断",
    "severity": "CRITICAL",
    "status": "DETECTED",
    "detectedAt": 1766900000000,
    "durationMs": 420000,
    "version": 1,
    "impact": {
      "deviceCount": 80,
      "channelCount": 120,
      "nodeCount": 1,
      "serviceCount": 1
    },
    "resources": [],
    "source": "zlm"
  },
  "trigger": {
    "metricKey": "zlm.node_health_rate",
    "value": 0,
    "threshold": 1,
    "operator": "LT",
    "observedAt": 1766900000000
  },
  "metricSnapshots": [],
  "alerts": [],
  "events": [],
  "stateChanges": [],
  "logReferences": [],
  "latestHandling": null,
  "reviewSummary": {
    "state": "NO_MATCH",
    "matches": []
  }
}
```

详情必须返回当前事实和引用资料的边界。历史复盘不得覆盖 `faultEvent` 的当前状态。

## 05. 历史复盘搜索

### `GET /api/v1/monitoring/fault-reviews`

权限：`Monitoring:Fault:View`。

查询参数：

```text
phenomenon
alertType
metricName
module
resourceType
rootCause
solution
version
environment
result
verification
reviewTimeFrom
reviewTimeTo
page
size
```

每条复盘返回：

```json
{
  "reviewId": "review-001",
  "summary": "节点心跳长期中断",
  "impactScope": "单个 ZLM 节点及其承载流",
  "rootCause": "节点进程异常退出",
  "remediationSteps": [],
  "requiresRestart": true,
  "requiresSwitch": true,
  "requiresConfigChange": false,
  "risk": "切换期间现有会话可能重连",
  "rollback": "恢复原节点权重并重新检查心跳",
  "applicableVersions": ["1.0.x"],
  "applicableEnvironments": ["production"],
  "verificationItems": [],
  "finalResult": "RECOVERED",
  "reviewedAt": 1766800000000,
  "matchReasons": [
    {
      "field": "metricName",
      "expected": "zlm.node_health_rate",
      "actual": "zlm.node_health_rate",
      "matched": true
    }
  ],
  "matchScore": 0.87,
  "applicabilityRisk": "VERSION_MATCH_ENVIRONMENT_MATCH",
  "inconsistentFields": []
}
```

没有匹配时返回空数组，并在故障详情中返回 `reviewSummary.state = NO_MATCH`。

## 06. 创建待复盘事件

### `POST /api/v1/monitoring/fault-events`

权限：`Monitoring:Fault:Create`。

请求体：

```json
{
  "title": "设备批量离线且暂无历史复盘",
  "severity": "ERROR",
  "observedAt": 1766900000000,
  "evidence": {
    "metricSnapshots": [],
    "alertIds": [],
    "eventIds": [],
    "logReferences": []
  },
  "handlingNotes": "已检查节点心跳，等待进一步处理",
  "initialResult": "UNKNOWN",
  "followUpItems": ["补充根因", "补充验证方式"]
}
```

响应状态为 `NO_MATCH` 或 `PENDING_REVIEW`，并返回新建故障事件及其版本号。

## 07. 修复执行

### `POST /api/v1/monitoring/fault-events/{faultEventId}/remediation-executions`

权限：`Monitoring:Remediation:Execute`。

请求体：

```json
{
  "planId": "plan-001",
  "idempotencyKey": "9d1b4f7a-8cd2-4c4c-8fa1-8c3d9e11a001",
  "expectedVersion": 1,
  "mode": "MANUAL_CONFIRMED",
  "targetResources": [],
  "confirmation": {
    "confirmed": true,
    "confirmedAt": 1766900100000,
    "reason": "已核对影响范围和回滚步骤"
  }
}
```

响应包括：

- `executionId`
- `taskId`
- `status`
- `startedAt`
- `auditId`
- `rollbackPlan`
- `riskNotice`

约束：

- 缺少权限返回 HTTP 403。
- 版本不匹配返回 HTTP 409。
- 重复幂等键返回已有执行记录或 HTTP 409，具体行为需要在 Apifox 评审中固定。
- 高风险动作必须有明确确认记录。

## 08. 查询修复执行

### `GET /api/v1/monitoring/fault-events/{faultEventId}/remediation-executions/{executionId}`

权限：`Monitoring:Fault:View`。

返回执行状态、任务关联、操作时间线、输出摘要、失败原因、重试信息和审计记录。不得返回敏感凭据或原始命令密钥。

## 09. 恢复验证

### `POST /api/v1/monitoring/fault-events/{faultEventId}/verifications`

权限：`Monitoring:Verification:Submit`。

请求体：

```json
{
  "executionId": "execution-001",
  "checks": [
    {
      "metricKey": "zlm.node_health_rate",
      "expected": 1,
      "actual": 1,
      "state": "PASS",
      "observedAt": 1766900200000,
      "source": "zlm"
    }
  ],
  "result": "VERIFIED_RECOVERED",
  "notes": "节点心跳恢复，媒体会话重新建立",
  "evidenceReferences": []
}
```

验证结果为 `NOT_RECOVERED` 或 `UNKNOWN` 时，故障上下文和执行记录必须保留，不能删除或覆盖。

## 10. 错误映射

| 场景 | HTTP | 业务码 | 要求 |
| --- | --- | --- | --- |
| 参数错误 | 400 | 按现有错误码规范 | 返回字段级原因 |
| 未登录 | 401 | 按现有认证规范 | 不返回业务数据 |
| 无权限 | 403 | 按现有权限规范 | 不泄漏资源存在性 |
| 资源不存在 | 404 | 按现有错误码规范 | 不返回其他故障内容 |
| 版本冲突 | 409 | 新增稳定错误码 | 返回当前版本和刷新提示 |
| 幂等冲突 | 409 | 新增稳定错误码 | 返回已有执行引用或明确冲突 |
| 来源部分失败 | 200 | 正常业务码 | `freshness.state = PARTIAL` |
| 聚合服务不可用 | 503 | 按现有服务错误规范 | 返回可重试提示 |
| 刷新过频 | 429 | 按现有限流规范 | 返回重试时间 |

具体业务码必须在 Apifox 和后端错误码表中固定，前端不得猜测字符串。

## 11. 权限

建议权限：

```text
Monitoring:View
Monitoring:Sensitive:View
Monitoring:Fault:View
Monitoring:Fault:Create
Monitoring:Remediation:Execute
Monitoring:Verification:Submit
Monitoring:Review:Manage
```

资源范围由后端根据当前登录用户和已有设备、通道、节点权限计算，前端不得通过隐藏字段扩大范围。

## 12. Apifox 交接和冻结要求

完成以下事项后，才能把状态从 `proposed_not_frozen` 改为 `frozen`：

1. 在 Voglander Apifox 项目中创建接口和模型。
2. 补齐成功、空数据、部分来源失败、未知数据、未登录、无权限、参数错误、资源不存在、版本冲突、幂等冲突和执行失败场景。
3. 固定权限、时间、分页、空值、错误码和状态枚举。
4. 导出脱敏项目文件和 Mock 清单。
5. 执行前端 `pnpm apifox:freeze` 和 `pnpm apifox:import`。
6. 在后端安装同版共享契约。
7. 记录 `exportSha256`、`contract.json` 的 `sha256` 和锁版本。
8. 通过跨仓契约一致性检查。

本目录不保存手工编写的本地 JSON Mock，也不把本文示例响应标记为正式 Mock。
