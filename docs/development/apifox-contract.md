# 先定契约，再独立开发

新需求先在 Apifox 的 Voglander 项目 `6629203`、分支 `6336767` 评审接口。约定方法、路径、参数类型与默认值、权限、HTTP 状态、业务码、空值、成功和失败响应。写操作要有回读，异步任务要有终态。记录场景键、接口与 Mock ID。兼容要求见 [API-01](api-rules.md)。

## 接收契约

契约维护者用[前端仓库的导出工具](https://github.com/lunasaw/voglander-vben-frontend/blob/dev/docs/apifox-contract.md)一次生成脱敏发布包。两端接收同一份发布包和独立核准的摘要。完整原件和私有用例留在仓库外。禁止手改生成物、从另一端覆盖本地差异或在 CI 中自动更新期望。

在后端仓根目录执行以下命令。`BUNDLE` 是私有交接目录，`SNAPSHOT_SHA256` 是审核过的快照摘要。首次安装或契约升级才需要前两行。

```sh
python3 -B scripts/backend-regression/shared_contract.py --install "$BUNDLE" --sha256 "$SNAPSHOT_SHA256"
git diff -- voglander-web/src/test/resources/apifox/shared
python3 -B scripts/backend-regression/shared_contract.py
python3 -B scripts/backend-regression/test_shared_contract.py
```

[快照和锁](../../voglander-web/src/test/resources/apifox/shared/lock.json)随测试资源提交。`exportSha256` 对应冻结输入，`sha256` 对应实际读取的 `contract.json`。按接口 ID 查 `spec.operations` 的参数、请求与响应结构，通过 `spec.definitions` 解析模型引用。旧 #287 私有回放还含脚本和步骤指纹，继续沿用[原验收入口](../../scripts/backend-regression/README.md)，不要把共享快照当作该套件的私有输入。

## 独立实现与验收

双方各自合入同版契约后再分别提交业务实现。开发用本仓资源，无需前端工程、前端服务或 Apifox 在线连接。用 [SharedApifox](../../voglander-web/src/test/java/io/github/lunasaw/voglander/web/api/runtime/SharedApifox.java) 按场景键或 Mock ID 和方法、模板路径读取期望。示例可查 [DeviceExportContractTest](../../voglander-web/src/test/java/io/github/lunasaw/voglander/service/task/DeviceExportContractTest.java)。调用 MockMvc 验证真实控制器输出和写后状态，遵循[独立验收](workflow.md#后端独立验收)和原有选测清单。样例不能直接作为被测响应。

## 区分正式响应和界面回放

正式样例的 HTTP 状态必须在同一接口的响应定义中声明。历史差异、故障注入、旧脚本和不可用的预览占位响应带有 `replayOnly` 标记，只用于复现界面行为。后端读取器拒绝把这些响应作为契约断言。前端在回放报告中单列这类规则。覆盖路由和核对状态码不能代替实际请求、权限、业务字段和写后状态的验收。

页面切换到同一接口的正式样例时，冻结工具保留 `history:<旧 Mock ID>:<原场景键>`。例如，国标目录下发失败用 `page:ProtocolLabGb28181:reject` 核对 HTTP 409，重试用 `page:ProtocolLabGb28181:retry` 核对 HTTP 202。图像采集用 `pair:image:invalidSchedule` 核对单次采集携带计划时间的拒绝响应。原有的任务重名提示只作界面回放。

正式 JSON 按声明校验必填字段、类型、枚举和可空性，原始文件与流仍单独检查。旧脚本只选取部分行时，样例标记为 `projection`，仅供原场景结合数据库状态断言。单独验收分页接口要选择含 `items` 和 `total` 的完整样例。例如，`pair:role:list` 是旧场景中的角色片段，`filtered:role:list` 才是独立的单条筛选页。

## 跨仓检查

两端在各自仓库推送同名 `contract/<lock.json 中的 version>` 分支，分别向 `dev` 提契约 PR。两份 PR 都完成前保留两个分支。契约 PR 可携带契约测试和工具，不能混入生产实现或 SQL。变更前先保留旧输入和失败证据，发现不一致时回到 Apifox 核对。

[Apifox cross-repository consistency](../../.github/workflows/apifox-contract.yml) 只读检出对端两个文件，逐字节比较锁和快照，并记录提交与摘要。对端不可读、版本漂移或内容不符均失败。后端还检查运行路由清单、PR 新增的 API 基线路由，以及独立保存的设备导出 JSON 和 CSV。路由登记不证明实现正确。历史条件开关、内部接口与暂缓功能仍按各自范围验收。

| 事件 | 对照的前端分支 |
| --- | --- |
| 目标为 dev 且修改共享文件的 PR | 同版本 contract 分支 |
| 普通 dev PR、dev 推送 | dev |
| 带新契约的发布 PR | dev |
| 其余发布 PR、发布分支推送 | main |

合并存在先后顺序。两次推送间若出现不一致，在第二端合入后重跑先合入端的检查。手动触发时选 dev 或发布分支核对实际状态。分支保护需在仓库设置中将此检查列为必需项。
