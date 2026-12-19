# 图像采集引用回收契约

Apifox Voglander，场景前缀 `be458:`，下列文件名去掉扩展名即场景后缀。保留原始业务正文，由 `test_issue_458.py` 按文件名升序拼接核验 SHA-256。

| 场景 | 操作与预期 |
|---|---|
| baseline、active、recovered、zero | 对原直播详情 GET 核实同一通话的原观看、采集复用、失主确认后和归零宽限期。尚在 RUNNING 的执行不因时间已过而撤销。 |
| unauth、forbidden | 详情请求缺登录或缺 Device:Cmd:Live，拒绝后原观看仍有效。 |
| stop-request、stop-ok | 原观看者通过 POST /api/v1/live/stop 正常归还最后一份引用，查询 zero。 |

用 MockMvc 执行候选业务及授权拦截器，外部存储、Redis、设备和媒体均模拟。仅对新版本且身份完整的采集借用启用失主回收。回退前先让新借用正常结束并核对存量，不在混跑旧版归还逻辑时接管计数，禁止按流名清零。
