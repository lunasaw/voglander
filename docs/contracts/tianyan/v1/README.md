# 天眼 V11 合成演练 API（C0）

此目录是双仓共享的候选接口基线，不是运行服务或浏览器验收结果。REST 成功返回平台 code/data 包装（code 为 0）；SSE 使用 Authorization 请求头，不在 URL 放凭据。详见 [完整实施计划](https://github.com/lunasaw/voglander/blob/4fc9cfcf56bbf52a6bb6a6f178e5b25fbf7c219a/docs/superpowers/plans/2026-12-06-tianyan-v11-implementation.md)。

- [OpenAPI](openapi.json)：资源、输入和成功响应。错误 HTTP 状态与信封另做 API conformance，不把 4xx/5xx 当成功。
- [SSE schema](feed.schema.json)：data 帧外层；初连或补发不能触发跳区，ready 之后才判定实时与新鲜。
- [合成夹具](fixtures/guangdong.synthetic.json)：A/B/C→A、空档和两类演练任务，不含真实目标。
- python3 docs/contracts/tianyan/v1/check_contract.py 只做静态契约和夹具检查，不测服务或数据库。
