package io.github.lunasaw.voglander.service.task;

// Generated from unmodified Apifox response bodies. Refresh with JSON escaping only.
// Project 6629203, branch 6336767, module 5669278, endpoint 547547066 (GET execution).
final class TaskMetricExamples {
    private TaskMetricExamples() {}

    // be450:missing · rule 17920162 · SHA256 fcd9dedbabd07cc35a22dc91eba2bbc6197758a015a0e1b68088ea5f22bc7118
    static final String MISSING = "{\"code\":720001,\"msg\":\"业务任务执行不存在\"}";

    // be450:retry · rule 17920161 · SHA256 0f19438d90f22ddcdec205dd227e05d9b57540f55a9fd7578dfb38921d93634f
    static final String RETRY = "{\"code\":0,\"msg\":\"操作成功\",\"data\":{\"attemptCount\":1,\"deadlineAt\":null,\"events\":[],\"executionId\":\"exec-450\",\"failureCode\":\"LEASE_EXPIRED\",\"failureMessage\":\"Execution lease expired\",\"finishedAt\":null,\"heartbeatAt\":null,\"maxAttempts\":2,\"nextAttemptTime\":1700000070000,\"plannedAt\":1700000000000,\"progressCurrent\":0,\"progressMessage\":null,\"progressRevision\":0,\"progressTotal\":null,\"resultRefId\":null,\"resultRefType\":null,\"resultSummary\":null,\"retryOriginExecutionId\":null,\"retryable\":true,\"scheduleVersion\":1,\"startedAt\":1700000000000,\"state\":\"RETRY_WAIT\",\"taskId\":\"task-450\"}}";
}
