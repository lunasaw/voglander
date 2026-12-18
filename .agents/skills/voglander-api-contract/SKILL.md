---
name: voglander-api-contract
description: Voglander API-01 契约审查与行为回放。用于新增路由、改既有接口、内部模型或序列化重构，以及权限、错误码、SSE、文件或媒体兼容性判断。
---

# 守住调用者可见行为

交接时分别对照 routes、schemas、errors、locations、reviewSignals 与运行摘要。Java 类型换名时，额外核旧客户端方法描述符、泛型、异常捕获与原始绑定错误。仓内无引用时标明仓外证据缺口。只改内部请求类也可能改变缺正文提示。

Apifox 分清接口定义、调试用例、自动化场景步骤和高级 Mock。无 responseExamples 时继续按接口 ID 查 Mock，再按请求方法和路径核场景步骤。用原始正文核对双端字节，保留版本、场景和步骤映射。区分模板展开与原文、单步和整场、真实 HTTP 和 MockMvc。发现不一致先保留两份输入及失败证据，不用一端复制覆盖另一端。

1. 按[接口规则](../../../docs/development/api-rules.md)从原 Controller 类和方法映射追到绑定、Req/VO、Assembler、业务实现、全局异常处理、认证过滤链及消费者。记录 HTTP 方法、路径、参数默认值、权限、拒绝、HTTP 与业务码，查[契约基线](../../../scripts/governance/api/baseline.json)、runtime-digests.json、原测试和 Apifox 已有场景。缺样例写缺口。
2. 可以调整内部 DO/DTO、Req/VO、装配器和编排，用适配层保持旧行为。删除已有响应字段等明确破坏先停该项，列旧值、新值、调用者及兼容方案，单独等明确决定，不要求前端配合。
3. 按[门禁](../voglander-governance/SKILL.md)确定 BASE，实施后执行 `python3 -B scripts/governance/gate.py api --base "$BASE"` 或核同轮已覆盖该检查的结果。小 Bug 保留必需 CI 契约检查，优先复用同候选同输入的必需检查回执，本地只跑受影响方法和场景，不另加整组。缺契约结果标待验。对照 voglander-web/target/api-contract.json 和 api-runtime.json。按[判据](../../../docs/development/api-results.md)分 ADD 兼容新增、EXTEND 候选兼容扩展、BLOCK 潜在破坏、实证确认破坏、REVIEW 或动态未定。核路由遮蔽、默认值与真实消费者。兼容项经复核授权才按文档登记，禁止自动改快照、摘要或跳过阻断。
4. 在同条件基准和候选回放受影响正常、未认证、越权、非法参数、异常和写后回读。核实际字节、AjaxResult、分页顺序、字段类型与 null、枚举时间和编码。按需查 SSE 事件名/顺序/断连、WebSocket 帧、文件头与内容、媒体票据/流及终止状态。记录场景、差异、证据和未测路径。静态及有限探针不能证明全运行时兼容。
5. JSON Mock 含共享及脚本内联样例一律先在 Apifox Voglander 维护，禁止本地手写或修补。私下记录项目、分支、接口、示例或用例、场景 ID、导出版本。两端独立脱敏副本逐字节核 SHA-256，转换另记。前端按场景离线，后端隔离依赖调用真实候选。历史输入保留原失败，未对齐不得算通过。未经授权不外发或写远端。
