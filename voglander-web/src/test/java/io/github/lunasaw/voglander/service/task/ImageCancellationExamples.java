package io.github.lunasaw.voglander.service.task;

// Generated from unmodified Apifox request and response bodies. Refresh with JSON escaping only.
// Project 6629203, branch 6336767, module 5669278, endpoints 547546956, 547547063 and 547547066.
final class ImageCancellationExamples {
    private ImageCancellationExamples() {}

    // be459:cancel · rule 17920225 · SHA256 180cedf4364ebd085a33177ff5ffefd02dd7e95a3bf189c37559490c951174fc
    static final String CANCEL = "{\"code\":0,\"msg\":\"操作成功\",\"data\":{\"activeExecution\":null,\"bizKey\":null,\"cancelledCount\":0,\"capabilities\":[\"PAUSE\",\"CANCEL\",\"MANUAL_RETRY\",\"PROGRESS\",\"RESCHEDULE\"],\"completedTime\":null,\"createTime\":1700000000000,\"description\":null,\"failedCount\":0,\"intervalSeconds\":null,\"lastExecuteTime\":1700000060000,\"lastExecutionId\":\"exec-459\",\"lastFailureCode\":null,\"lastFailureMessage\":null,\"missedCount\":0,\"nextPlanTime\":null,\"organizationId\":null,\"originExecutionId\":null,\"originTaskId\":null,\"ownerId\":\"1\",\"ownerType\":\"USER\",\"plannedCount\":1,\"priority\":0,\"progressCurrent\":0,\"progressMessage\":null,\"progressRevision\":0,\"progressTotal\":0,\"resultRefId\":null,\"resultRefType\":null,\"resultSummary\":null,\"scheduleEndTime\":null,\"scheduleStartTime\":null,\"scheduleVersion\":1,\"state\":\"CANCELLING\",\"subjectId\":\"channel-459\",\"subjectType\":\"CAMERA\",\"successCount\":0,\"taskId\":\"task-459\",\"taskMode\":\"ONCE\",\"taskName\":\"采集 459\",\"taskType\":\"IMAGE_COLLECTION\",\"updateTime\":1700000060000,\"version\":5}}";

    // be459:cancel-request · request 443503999 · SHA256 18f7f8ce1a7cf19d36eb36272411a18bca6a51d98859bc78da63014f4bd3b7fd
    static final String CANCEL_REQUEST = "{\"expectedVersion\":4}";

    // be459:execution · rule 17920230 · SHA256 6469fdf85bd0239b29adcbac4c76d64b104eea26ed7dbe0a086a29bab5ee37d1
    static final String EXECUTION = "{\"code\":0,\"msg\":\"操作成功\",\"data\":{\"attemptCount\":1,\"deadlineAt\":null,\"events\":[{\"actorId\":null,\"actorType\":null,\"attemptNo\":1,\"eventData\":\"{}\",\"eventId\":\"evt-459\",\"eventType\":\"CANCELLED\",\"executionId\":\"exec-459\",\"failureCode\":null,\"failureMessage\":null,\"fromState\":\"RUNNING\",\"occurredAt\":1700000060000,\"progressCurrent\":null,\"progressMessage\":null,\"progressTotal\":null,\"taskId\":\"task-459\",\"toState\":\"CANCELLED\"}],\"executionId\":\"exec-459\",\"failureCode\":null,\"failureMessage\":null,\"finishedAt\":1700000060000,\"heartbeatAt\":1700000000000,\"maxAttempts\":1,\"nextAttemptTime\":null,\"plannedAt\":1700000000000,\"progressCurrent\":0,\"progressMessage\":null,\"progressRevision\":0,\"progressTotal\":0,\"resultRefId\":null,\"resultRefType\":null,\"resultSummary\":null,\"retryOriginExecutionId\":null,\"retryable\":false,\"scheduleVersion\":1,\"startedAt\":1700000000000,\"state\":\"CANCELLED\",\"taskId\":\"task-459\"}}";

    // be459:forbidden · rule 17920227 · SHA256 0f78893dd9367469450f55ca0764b736ced223e51e38a0ea56f9d8a52d2b02c7
    static final String FORBIDDEN = "{\"code\":720006,\"msg\":\"没有业务任务操作权限\"}";

    // be459:forbidden-request · request 443504001 · SHA256 18f7f8ce1a7cf19d36eb36272411a18bca6a51d98859bc78da63014f4bd3b7fd
    static final String FORBIDDEN_REQUEST = "{\"expectedVersion\":4}";

    // be459:missing · rule 17920231 · SHA256 fcd9dedbabd07cc35a22dc91eba2bbc6197758a015a0e1b68088ea5f22bc7118
    static final String MISSING = "{\"code\":720001,\"msg\":\"业务任务执行不存在\"}";

    // be459:periodic · rule 17920232 · SHA256 a10c3a2b6a66aa5cff96ddaa9020d97725c942f7a462f89b6da7e93d4d65acde
    static final String PERIODIC = "{\"code\":0,\"msg\":\"操作成功\",\"data\":{\"activeExecution\":null,\"bizKey\":null,\"cancelledCount\":1,\"capabilities\":[\"PAUSE\",\"CANCEL\",\"MANUAL_RETRY\",\"PROGRESS\",\"RESCHEDULE\"],\"completedTime\":1700000060000,\"createTime\":1700000000000,\"description\":null,\"failedCount\":0,\"intervalSeconds\":60,\"lastExecuteTime\":1700000060000,\"lastExecutionId\":\"exec-459\",\"lastFailureCode\":null,\"lastFailureMessage\":null,\"missedCount\":0,\"nextPlanTime\":null,\"organizationId\":null,\"originExecutionId\":null,\"originTaskId\":null,\"ownerId\":\"1\",\"ownerType\":\"USER\",\"plannedCount\":2,\"priority\":0,\"progressCurrent\":0,\"progressMessage\":null,\"progressRevision\":0,\"progressTotal\":0,\"resultRefId\":null,\"resultRefType\":null,\"resultSummary\":null,\"scheduleEndTime\":1700000000000,\"scheduleStartTime\":1699999940000,\"scheduleVersion\":1,\"state\":\"CANCELLED\",\"subjectId\":\"channel-459\",\"subjectType\":\"CAMERA\",\"successCount\":1,\"taskId\":\"task-459\",\"taskMode\":\"FIXED_RATE\",\"taskName\":\"采集 459\",\"taskType\":\"IMAGE_COLLECTION\",\"updateTime\":1700000060000,\"version\":6}}";

    // be459:stale · rule 17920226 · SHA256 45c1078e3b010d0389b61a8ed50fb673481308ba9020dc93c520c70837e338ed
    static final String STALE = "{\"code\":720003,\"msg\":\"业务任务状态不允许该操作\"}";

    // be459:stale-request · request 443504000 · SHA256 fd7f8b6a1c748d71a1d8a06b8b7bbcaff0893c4a9051f21f4810da03159296f6
    static final String STALE_REQUEST = "{\"expectedVersion\":3}";

    // be459:task · rule 17920229 · SHA256 018afd9594e924d26b61b73ea89f7d0da74e952dff0715b3c6c37435453a6509
    static final String TASK = "{\"code\":0,\"msg\":\"操作成功\",\"data\":{\"activeExecution\":null,\"bizKey\":null,\"cancelledCount\":1,\"capabilities\":[\"PAUSE\",\"CANCEL\",\"MANUAL_RETRY\",\"PROGRESS\",\"RESCHEDULE\"],\"completedTime\":1700000060000,\"createTime\":1700000000000,\"description\":null,\"failedCount\":0,\"intervalSeconds\":null,\"lastExecuteTime\":1700000060000,\"lastExecutionId\":\"exec-459\",\"lastFailureCode\":null,\"lastFailureMessage\":null,\"missedCount\":0,\"nextPlanTime\":null,\"organizationId\":null,\"originExecutionId\":null,\"originTaskId\":null,\"ownerId\":\"1\",\"ownerType\":\"USER\",\"plannedCount\":1,\"priority\":0,\"progressCurrent\":0,\"progressMessage\":null,\"progressRevision\":0,\"progressTotal\":0,\"resultRefId\":null,\"resultRefType\":null,\"resultSummary\":null,\"scheduleEndTime\":null,\"scheduleStartTime\":null,\"scheduleVersion\":1,\"state\":\"CANCELLED\",\"subjectId\":\"channel-459\",\"subjectType\":\"CAMERA\",\"successCount\":0,\"taskId\":\"task-459\",\"taskMode\":\"ONCE\",\"taskName\":\"采集 459\",\"taskType\":\"IMAGE_COLLECTION\",\"updateTime\":1700000060000,\"version\":6}}";

    // be459:unauth · rule 17920228 · SHA256 4496f69ba4bb77008ccacc66082d431fdca4f4b0b7e080c96151adf689c6cd76
    static final String UNAUTH = "{\"code\":401,\"msg\":\"未登录或 token 已过期\"}";

    // be459:unauth-request · request 443504002 · SHA256 18f7f8ce1a7cf19d36eb36272411a18bca6a51d98859bc78da63014f4bd3b7fd
    static final String UNAUTH_REQUEST = "{\"expectedVersion\":4}";
}
