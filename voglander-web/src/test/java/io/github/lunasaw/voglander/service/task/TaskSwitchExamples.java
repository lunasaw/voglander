package io.github.lunasaw.voglander.service.task;

// Generated from unmodified Apifox response bodies. Refresh with JSON escaping only.
// Project 6629203, branch 6336767, module 5669278, endpoints 547547061 and 547547066.
final class TaskSwitchExamples {
    private TaskSwitchExamples() {}

    // be451:disabled · rule 17920197 · SHA256 f1a9ee0bac130624b6452ef479d359ebf2984f7f8a0c8c9540eafdba3372e9ed
    static final String DISABLED = "{\"code\":0,\"msg\":\"操作成功\",\"data\":{\"schedulerEnabled\":false}}";

    // be451:enabled · rule 17920198 · SHA256 4d816a4b9b6dbf942850e68c36e1508d9c10cb8c51d82829173f302f16813be9
    static final String ENABLED = "{\"code\":0,\"msg\":\"操作成功\",\"data\":{\"schedulerEnabled\":true}}";

    // be451:forbidden · rule 17920202 · SHA256 0f78893dd9367469450f55ca0764b736ced223e51e38a0ea56f9d8a52d2b02c7
    static final String FORBIDDEN = "{\"code\":720006,\"msg\":\"没有业务任务操作权限\"}";

    // be451:missing · rule 17920200 · SHA256 fcd9dedbabd07cc35a22dc91eba2bbc6197758a015a0e1b68088ea5f22bc7118
    static final String MISSING = "{\"code\":720001,\"msg\":\"业务任务执行不存在\"}";

    // be451:query · rule 17920199 · SHA256 98c6ed69dc219f077519e9b05a8ccb1e9387b17458a9c24d5ad94943710dd563
    static final String QUERY = "{\"code\":0,\"msg\":\"操作成功\",\"data\":{\"attemptCount\":1,\"deadlineAt\":null,\"events\":[],\"executionId\":\"exec-451\",\"failureCode\":\"LEASE_EXPIRED\",\"failureMessage\":\"Execution lease expired\",\"finishedAt\":null,\"heartbeatAt\":null,\"maxAttempts\":2,\"nextAttemptTime\":1700000070000,\"plannedAt\":1700000000000,\"progressCurrent\":0,\"progressMessage\":null,\"progressRevision\":0,\"progressTotal\":null,\"resultRefId\":null,\"resultRefType\":null,\"resultSummary\":null,\"retryOriginExecutionId\":null,\"retryable\":true,\"scheduleVersion\":1,\"startedAt\":1700000000000,\"state\":\"RETRY_WAIT\",\"taskId\":\"task-451\"}}";

    // be451:unauth · rule 17920201 · SHA256 4496f69ba4bb77008ccacc66082d431fdca4f4b0b7e080c96151adf689c6cd76
    static final String UNAUTH = "{\"code\":401,\"msg\":\"未登录或 token 已过期\"}";
}
