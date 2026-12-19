# 录像计划

[需求 #483](https://github.com/lunasaw/voglander/issues/483) 适用于已纳管的国标摄像头、国标 NVR 通道和已授权的 ONVIF 机位。每个协议、设备、通道组合只允许一个计划。停用保留计划，重新启用时修改原计划。

## 开启与权限

计划开关 `voglander.recording-plans.enabled` 默认关闭。显式启用该开关和 `voglander.task.runtime-enabled`，同时保持 `voglander.task.enabled` 开启（默认开启），才会注册控制器和执行器。原有云录像、直播、回放和手动 ONVIF 录像接口保持原样。

计划管理只接受 Bearer 请求头。用户须为已启用的站点管理员，具备 `Device:Cmd:Live`。ONVIF 还要求 `Media:Onvif:List` 和 `Media:Onvif:Operate`。每轮执行重新检查有效授权和来源。ONVIF 还会复核网络范围、受信厂商与序列号、凭据规则、profile 和所属节点。凭据和取流地址只供当次连接，计划、任务和接口不保存它们。

## 接口和状态

| 方法 | 路径 | 约定 | Apifox 接口 |
| --- | --- | --- | --- |
| POST | `/api/v1/recording-plans` | 指定 protocol、deviceId、channelId、zoneId、days、start、end。初始启用，revision 为 1。 | 550062320 |
| PUT | `/api/v1/recording-plans/{id}` | 提供当前 revision、zoneId、days、start、end 和 enabled。来源不可更换。 | 550062321 |
| POST | `/api/v1/recording-plans/{id}/disable` | 仅提供当前 revision。已在运行时，继续回读到 STOPPED。 | 550062322 |
| GET | `/api/v1/recording-plans/{id}` | 读取计划设置和最近确认的执行状态。 | 550062323 |
| GET | `/api/v1/recording-plans` | 按 id 升序，afterId 默认 0，limit 默认为 50，范围为 1 到 100。授权过滤先于分页。 | 550062324 |

protocol 取 GB28181 或 ONVIF。国标设备和通道均为 20 位编号，ONVIF 使用登记的机位 ID 和精确 profile token。days 为不重复的 ISO 周几，1 表示周一，7 表示周日。时段按指定 IANA 时区的本地时钟比较，精确到分钟，含开始、排除结束。结束早于开始表示次日结束，按开始日计算。开始和结束相同的时段无效。夏令时跳过的时刻不补录，重复的时刻按每个实际瞬间判断。

成功使用 HTTP 200 和 AjaxResult 业务码 0。错误的 HTTP 和业务码相同。400 表示参数无效，401 表示会话无效，403 表示授权不足，404 表示计划或来源不存在，409 表示来源重复或修订冲突，503 表示依赖暂不可用。创建和更新只确认期望设置。STARTING 表示已分配运行代次，RECORDING 表示节点已确认 MP4 录制，STOPPING 表示正在释放，STOPPED 表示已释放，FAILED 表示未能执行或确认。失败后仍须核实本代次，不能凭此认定资源已释放。

## 调度与恢复

- 既有业务任务运行器每轮最多查看 32 个到期计划，比较版本和下次检查时间。按本地分钟边界计算下一次检查，以数据库条件更新和同一事务内的 ONCE 任务保障多实例投递。无需工作时只推进检查时间。正常状态约每分钟复核一次，队列积压、依赖超时等可能延后启停。
- 执行按计划版本领取 120 秒持有权，并在媒体阶段核实时续期。过期执行不能写回新代次。重启或超时按当前时段重新判断。已确认的同一代理可接续，状态未知则保留身份下轮重试，不补录过去时段。
- 国标沿用直播服务和原有流锁，先记账后领取专属引用。登记的引用包含会话行、Call-ID、媒体节点、建流代次和领取凭据。归还时复核相同会话，只消费该引用。ONVIF 通过已授权的 SOAP 取流。两者均使用独立的 ZLM 代理，app 固定为 `record-plan`，stream 为 `plan_<来源摘要>_<运行代次>`。来源摘要是节点 ID、设备 ID、通道 ID 按换行连接后的 UTF-8 SHA-256 前 32 个小写十六进制字符。运行代次为 32 个小写十六进制字符。
- 部署方应为计划保留上述 ZLM 名称空间，确保对应节点可访问来源 RTSP，支持 MP4 和代理状态查询。只在确认空闲后为本代分配代理。节点登记主键变化、代次不明、删除未确认时不释放其他资源。存储管理仅可认可同节点主键、同来源、同流、时间完整落在已结束且确认归属的代次内的片段。

## 三库变更和回退

增量 [SQLite](../../sql/migration/sqlite/1.0.45-recording-plans.sql)、[MySQL](../../sql/migration/mysql/1.0.45-recording-plans.sql) 和 [PostgreSQL](../../sql/migration/postgresql/1.0.45-recording-plans.sql) 添加 `tb_recording_plan`、`tb_recording_run` 以及来源唯一约束、到期索引和流唯一约束。三库按 [1.0.44 录像归档](../../sql/migration/1.0.44-RECORDING-ARCHIVES.md) 再 1.0.45 录像计划的顺序升级。SQLite 沿用现有启动检查和增量历史登记，前一迁移键为 `1.0.44-recording-archives`。MySQL 和 PostgreSQL 在启用前由运维备份并依次执行对应增量。归档和计划的功能开关相互独立。

先保持任务运行器开启，逐条停用计划并核对 STOPPED、运行代次已关闭、计划代理和引用均已释放。FAILED 或节点不可达时先恢复依赖并复核持有关系。确认没有待处理计划任务后再关闭计划开关，最后才可关闭任务运行器。功能回退保留表、迁移历史和归档，便于核查所有权。旧程序若不能识别新增 SQLite 迁移，需先离线备份本版数据库和运行记录，使用升级前快照及经复核的后续业务数据恢复方案。禁止对运行库直接删表或清除历史。

## Mock 契约证据

Apifox Voglander 项目 6629203，分支 6336767，模块 5669278，场景 9186215。版本 `2026-12-19T15:42:31.000Z` 的 12 步调试用例从 6052004 到 6051993。原样保留[脱敏导出](../../voglander-web/src/test/resources/recording-plans-483.json)，SHA-256 为 `f104021bc1169e070173a9a2e240ea03ae3cf81ac10737062c4036aca6600033`。

`RecordingPlanContractTest` 通过 MockMvc 保留 JWT 拦截、绑定、计划管理、任务处理、GB 引用和 ONVIF 信任核查。替代数据库、缓存、时钟、任务队列、账户、设备及媒体通信。静态清单与契约测试均不代表三库实测、摄像头或媒体环境验收。
