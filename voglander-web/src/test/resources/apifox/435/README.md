# 设备清单导出契约样本

来源为 Apifox Voglander 项目 6629203、分支 6336767、模块 5669278 的 `backend-435-v2` 脱敏导出。提交接口 550016270，下载接口 550016273，任务详情 547547063。场景 9185353、9185440、9185441 依次包含 13/42、15/45、11/33 个请求/断言，合计 39/120。原始联合场景 SHA-256 为 `73dace369a254605b007e29ec4fb9671734cd9f88d9897bca0ab608c73132f73`，高级 Mock 导出为 `07dd951338a17426313e573382c7cd042412c0640f214dc0f2cdcbd4b9a97a9c`。

场景文件从每个启用步骤保留步骤编号、ID、接口和用例 ID，提取方法、路径、启用的头与路径参数、原请求正文文本。提取平台断言中的状态、业务码、总数和断言数。响应从高级 Mock 17919733–17919741、17919787–17919788 按原顺序保留 endpointId、mockId、httpCode 和原始 raw 文本。用 Python `json.dumps(..., ensure_ascii=False, indent=2)` 输出 UTF-8，末尾附一个 LF。下载样本 17919742 的原始 UTF-8 CRLF 字节编码为单行 Base64 加 LF，解码后 SHA-256 为 `692e6560ecfcb4506cd109ebb92f6c8ea5f68e72ff0d6c8bd207163178cf3878`。仅在 Apifox 维护接口样本，变更后重新导出和生成，禁止本地编辑请求和期望值。

`DeviceExportContractTest` 将原平台断言映射为进程内断言。任务标识和授权由当前执行动态注入，HTTP 状态、响应字段、内容和写入后的业务事实均来自实际控制器与任务代码。旧路径另外引用 `LegacyExportTaskRouteNegativeTest.removedRoutes` 的路径列表，不使用其历史请求正文。

| 生成物 | SHA-256 |
| --- | --- |
| 17919742.csv.b64 | 532b5c9c7d6b90c6e840413ecffbf3b260c1f00c5a87e5c80cb14f87bee871f1 |
| 9185353.json | 5c89e56d419455299e87b25b046a7aa0c4748705803f9e967c8d7c7e6b88a407 |
| 9185440.json | 41ae01dea25402e636218ad3caaba605a44775dd88ec26bb00982acb1ea47c4f |
| 9185441.json | 332efdc0148681cce5c48fc03840dc2f960bb06baca090909f4ee252d7390a56 |
| responses.json | 55b35ac1ff87540953158f50f8a4ce7c422ceb624c6c6ceb641afc65975e6a0a |
