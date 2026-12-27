# 设备感知事件 V1.0 本地登记与资源授权

部署侧受控运维账户使用已核准的后端包执行一次性命令。站点负责人提供固定站点和数据库位置，平台授权管理员确认资源归属、设备时区、目标用户或角色及变更原因。命令按本机进程账户记名，不接受自报操作者。它只装配登记、授权和事务组件，不启动 HTTP、SIP、定时任务或媒体服务，不创建数据库、用户、菜单或表。

## 执行前

1. 按数据库方言核对备份与恢复点、[1.0.48 登记及 ACL](../../sql/migration/1.0.48-EVENT-PLATFORM-PREREQUISITES.md) 和 [1.0.49 事件](../../sql/migration/1.0.49-DEVICE-EVENTS.md) 的实际迁移结果。旧库只走增量。命令分别报告必需表、菜单行和可用的迁移记录。索引、外键、约束及升级次序按迁移说明核实。
2. 所有节点使用同一个固定的 `voglander.site-id`，不能用网关节点名代替。站点首位必须是英文字母或数字，后续还可用 `_ . : -`，总长不超过 128。配置缺失、非法或与已保存的数据不一致时，停止相关事件操作。已有数据不能随配置改归属。
3. 在仓库外准备当前操作系统账户独占的目录，权限为 `0700`。设置 `umask 077`，输入文件和回执归该账户所有，权限为 `0600` 或 `0400`，不能用符号链接。回执只允许新建。目录中的配置、变更集与逐项回执均按敏感数据保管，不进版本库、普通日志或工单。原因只写审批依据和操作意图，勿夹带凭据或报文。
4. 从部署配置提取已解析的站点和主数据源，保存为 UTF-8 的 `deployment.properties`。示例中的站点、设备、路径和主体均为占位值。

```properties
voglander.site-id=site-a
spring.datasource.url=jdbc:sqlite:/absolute/path/to/existing.db
```

SQLite 必须使用已存在的常规文件绝对路径，不附带参数。预览和复核只读打开，执行用读写模式并开启外键和 IMMEDIATE 事务。也可按部署使用 `spring.datasource.dynamic.datasource.master.url` 和同前缀的 `username`、`password`，保留 `spring.datasource.dynamic.primary=master`。两种 URL 只能出现一种。MySQL 和 PostgreSQL 使用单主机、单库路径和独立凭据字段，URL 可分别附加 `?sslMode=VERIFY_IDENTITY` 或 `?sslmode=verify-full`。按各方言完成独立验证后再用于相应环境。不要把密码写在 URL、命令行或回执中。

## 调用方式

保持后端应用原有的默认启动入口。显式指定维护主类，使用已打包的 `voglander.jar`。以下命令在上述私有目录中运行。每个操作创建自己的变更集和全新回执文件。

```bash
umask 077
run_event_maintenance() {
  java -Dloader.main=io.github.lunasaw.voglander.web.maintenance.EventMaintenanceCommand \
    -cp /absolute/path/to/voglander.jar org.springframework.boot.loader.launch.PropertiesLauncher \
    --config ./deployment.properties "$@"
}

run_event_maintenance --request ./inspect.properties --receipt ./inventory.jsonl
run_event_maintenance --request ./change.properties --receipt ./preview.jsonl
# 人工核对预览的站点、资源、主体、版本、变更和影响范围后，才执行下一条。
run_event_maintenance --request ./change.properties --receipt ./applied.jsonl \
  --apply ./preview.jsonl --site site-a
run_event_maintenance --request ./change.properties --receipt ./verified.jsonl \
  --verify ./applied.jsonl
```

默认只预览。`--apply` 需要提供同一输入文件产生的预览及明确的站点。`--verify` 使用原输入和执行回执，只读核对执行后的版本及权限。更换批次、数据库 URL、站点、输入内容、回执类型或条目顺序时拒绝继续。不要编辑回执。摘要用于核对内容，受控账户和目录权限构成访问边界。

### 盘点

```properties
batch=inspect-001
site=site-a
1.action=inspect
1.deviceId=NVR-A
```

省略设备可盘点全站，指定 `1.channelId` 时须同时指定设备。增加 `1.principal=USER` 和 `1.principalId=81` 可查启用角色、菜单、功能码和资源范围。角色可用 `ROLE`，同时展示其启用成员的有效范围。受控回执的 `result.before` 含以下信息。

- `findings` 列出必需表、事件菜单、缺失登记、缺失时区、重复归属、孤立通道、未知协议和需复查的国标 `id1` 来源。缺表先修复迁移，菜单待处理时按平台流程补齐。若有 `schema_migration_history`，逐项核对 1.0.48 至 1.0.50 的 `MIGRATION_RECORDED` 或 `MIGRATION_UNRECORDED`。手工升级后可能没有相应记录，需另查部署凭据。没有台账表时标记 `MIGRATION_HISTORY_UNAVAILABLE`。普通国标来源使用 `gb1`，不根据首包内容改策略。
- `assets` 给出资产当前的 `assetVersion` 和目录。设备和通道按主键逐页读取。设备 ID 与通道 ID 是业务编号。
- `registrations` 给出当前与历史代次的 `registrationId`、`channelRegistrationId`、`authVersion`、状态和时区。通道使用该行返回的有效版本，不能用父设备版本推算。缺失的时区字段表示未冻结。
- `rules` 给出关联的资源规则。`access` 分开展示菜单、功能码和有效资源范围。角色有规则不代表成员一定可见，必须结合启用状态及其余角色和用户规则判断。

### 补登记

```properties
batch=reconcile-001
site=site-a
1.action=reconcile
1.reason=现场核对当前目录归属
1.deviceId=NVR-A
1.assetVersion=<复制本次盘点的资产版本>
1.confirmedChannels=A,B
```

变更集从 `1` 开始连续编号，每项都要独立填齐字段。相互依赖的更改分批预览和执行。每个设备及其通道在同一事务中处理。只补有效国标资产，不替换有冲突的登记，不补历史告警，不创建事件或授权。省略 `confirmedChannels` 只处理父设备，明确列出经核实的当前子通道才会补登记。设备换代后，旧目录缓存不能证明同号通道的新归属。先核对现有目录、实际设备和接入关系，再提交新的补登记预览。

### 时区与换代

```properties
batch=zone-001
site=site-a
1.action=set-zone
1.reason=已核实设备时区
1.deviceId=NVR-A
1.registrationId=<当前设备登记 ID>
1.authVersion=<当前设备版本>
1.expectedZone=NONE
1.zone=Asia/Shanghai
```

- 首次冻结用 `expectedZone=NONE`，保留设备登记并提升版本。更改已冻结时区须提供原时区，变更会换代并退役旧子登记。新时区须为 Java 时区库支持的 IANA 名称，如 `UTC` 或 `Asia/Shanghai`。不得填纯偏移。历史时间保持原值。
- 实际换设备时，改用 `action=rotate`，填写原因、当前设备编号、登记 ID、版本和 `assetVersion`。去掉 `expectedZone`，仅在确认新设备时区后填写 `zone`，未确认时直接省略该字段。
- 同号原地更换单个通道时，在 `rotate` 的设备字段基础上填写 `channelId`、`channelRegistrationId`，使用通道行的 `authVersion`，不带时区字段。其他通道保持原身份。
- 核对执行回执的新旧代次和 `changes` 中待确认通道、待授权范围。换代不继承旧代次的单独授权。变更后安排相关接入会话重新鉴权并确认当前目录。跨进程维护不会直接刷新应用内会话，写入路径按数据库中的登记和版本再次校验。

### 授权、撤销和历史

```properties
batch=grant-001
site=site-a
1.action=grant
1.reason=仅授权已核实的通道
1.principal=ROLE
1.principalId=91
1.scope=CHANNEL
1.effect=ALLOW
1.deviceId=NVR-A
1.registrationId=<父设备登记 ID>
1.channelId=A
1.channelRegistrationId=<子通道登记 ID>
1.authVersion=<子通道有效版本>
```

每条规则单独提交。仅接受存在且启用的 `USER` 或 `ROLE` 及其正整数 ID。先按现有管理流程分配菜单和 `Device:Device:Query` 功能码，再核对资源规则。未命中 ALLOW 默认拒绝，显式 DENY 优先。

| 范围 | 目标字段 | 影响 |
|---|---|---|
| CHANNEL | 示例中的父子登记、两个编号和有效版本 | 只覆盖该通道代次，不包含设备级事件 |
| DEVICE | 设备编号、设备登记和设备版本 | 该设备代次及其通道 |
| SITE | 省略编号、登记和版本字段 | 全站，涵盖历史和未来登记，须核对扩大或收缩后的范围 |

显式历史操作需提供确切的已退役或已删除登记及其当前有效版本，增加 `1.historical=true`。不要将旧登记作为同号新设备提交。变更已有规则的效果时同时提供原规则的三项版本信息。撤销时用 `action=revoke`，保留原主体、范围和目标，移除 `effect`，增加以下字段。

```properties
1.aclId=<准确的原规则 ID>
1.expectedEffect=ALLOW
1.updatedAt=<原规则的 UTC 纳秒时间戳>
```

预览比较 `result.before.access` 和 `result.after.access`。撤掉 DENY 可能恢复其他 ALLOW。撤销本批新增规则时只针对该条执行回执中的新 ID、效果和时间戳。还原效果时提交相反的 `grant`，填当前版本和原效果。恢复已撤规则需重新授权并核对差异。目标或版本已经变化时停止，重新盘点。不能复活旧身份、回写历史事件、整批覆盖 ACL 或恢复旧会话。

## 回执和故障处理

每行回执对应一项，包含操作者、批次、站点、UTC 时间、动作、原因、版本、状态和差异。预览登记动作时尚未生成新 ID，先看 `changes`，执行后看 `result.after`。检查 `--verify` 复核结果，用真实授权用户和对照用户另验登录、菜单、列表总数、详情与逐帧 SSE。工具不伪造会话。

| 退出码 | 处理 |
|---|---|
| 0 | 本次条目均执行成功。仍需检查待处置项与有效访问范围 |
| 1 | 存在失败项。核对各行状态，保留成功项，只对失败项修正后重新预览。原预览中失败的条目不会被应用 |
| 2 | 参数、文件权限、站点、回执或执行环境异常。若回执写出中断，先盘点已提交数据，再决定是否重试 |

同一批补登记或相同新增授权重跑不会重复创建。发现 `PREVIEW_CHANGED`、`RULE_VERSION_CHANGED`、`AUTH_VERSION_CHANGED` 或 `READBACK_CHANGED` 时停止使用旧预览。发现错归或越权时立即按部署流程停止受影响的采集或读取，保全受控凭据和历史记录，精确撤权并重新鉴权。错误的换代或时区只能通过新的受控操作纠正。

## 国标重登与授权切换

已登记的国标 NVR 在相同端点重登时保留设备类型、通道、时区与授权。显式换代仍需重新确定归属和授权。已过期的可信会话不能通过迟到回调覆盖当前资产。

绑定要求接入节点在接收 REGISTER 之前已经观察到父设备和通道的已提交版本。节点启动后读取有效版本，本地写事务提交后记入可见时间。其他进程刚完成换代、节点尚未加载或本机版本记录被淘汰时，第一次登记可能只完成现有登录。在本站点确认变更已经提交并可见后，用新的独占 TCP 连接重新认证。未证实的会话不写入 V1，旧告警路径保留。

列表和详情每次复核、事件流每帧投递均重新取得一致的权限视图。功能权限、用户规则和分批角色规则使用同一份已提交快照。规则转换先加新限制，再收回旧限制。
