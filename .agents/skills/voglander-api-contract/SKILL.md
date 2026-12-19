---
name: voglander-api-contract
description: Voglander API-01 兼容审查与 Mock 数据的接口契约测试。用于新增路由、修改既有接口、内部模型或序列化重构，以及权限、错误码、SSE、文件或媒体行为回放。
---

# 守住调用者可见行为

交接时分别对照 routes、schemas、errors、locations、reviewSignals 与运行摘要。Java 类型换名时，额外核旧客户端方法描述符、泛型、异常捕获与原始绑定错误。仓内无引用时标明仓外证据缺口。只改内部请求类也可能改变缺正文提示。

Apifox 分清接口定义、调试用例、自动化场景步骤和高级 Mock。无 responseExamples 时继续按接口 ID 查 Mock，再按请求方法和路径核场景步骤。用原始正文核对双端字节，保留版本、场景和步骤映射。区分模板展开与原文、单步和整场、真实 HTTP 和 MockMvc。发现不一致先保留两份输入及失败证据，不用一端复制覆盖另一端。

1. 按[接口规则](../../../docs/development/api-rules.md)从原 Controller 类和方法映射追到绑定、Req/VO、Assembler、业务实现、全局异常处理、认证过滤链及消费者。记录 HTTP 方法、路径、参数默认值、权限、拒绝、HTTP 与业务码，查[契约基线](../../../scripts/governance/api/baseline.json)、runtime-digests.json、原测试和 Apifox 已有场景。缺场景先在 Apifox 补契约，未补齐标缺口。
2. 可以调整内部 DO/DTO、Req/VO、装配器和编排，用适配层保持旧行为。删除已有响应字段等明确破坏先停该项，列旧值、新值、调用者及兼容方案，单独等明确决定，不要求前端配合。
3. **日常用 Mock 数据做[进程内接口契约测试](../../../docs/development/workflow.md#后端独立验收)。** 接口 JSON Mock 含脚本内联样例一律先在 Apifox Voglander 维护。记录项目、分支、接口、示例或用例、场景 ID 和导出版本。两端独立脱敏副本按原始字节核 SHA-256，转换另记。缺样例或摘要不符时保留原输入和失败证据，禁止本地手写、修补或改期望。未对齐不得算通过。未经授权不外发或写远端。
4. 在同条件的基准和候选上用 MockMvc 等入口回放受影响的成功、未认证、越权、非法参数、异常和写后回读。Mock 数据、存储、缓存、时钟、设备、媒体及其他外部服务。保留绑定、适用的鉴权链、被测业务、异常映射和序列化，禁止将预制响应当作实测。核实际字节、AjaxResult、分页顺序、字段类型、null、枚举时间和编码。按需查 SSE 顺序与断连、WebSocket 帧、文件头与内容、媒体票据、回调与终态。仅用户明确要求真实验收时才进入指定环境，全量另需明确要求。
5. [工程门禁](../voglander-governance/SKILL.md)单独核对 BASE、同候选和同输入的必需 CI 结果。对照 `voglander-web/target/api-contract.json` 和 `api-runtime.json`，按[判据](../../../docs/development/api-results.md)区分 ADD、EXTEND、BLOCK、实证确认破坏、REVIEW 或动态未定。核路由遮蔽、默认值与实际消费者。缺结果标待验，不自动加跑整组。兼容项经复核授权才登记，禁止自动改快照、摘要或跳过阻断。分列场景实跑结果、差异、未测路径及 CI 结论。
