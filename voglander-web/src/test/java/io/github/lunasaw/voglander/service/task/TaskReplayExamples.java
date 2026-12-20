package io.github.lunasaw.voglander.service.task;

/** Generated from Apifox Voglander 6629203, main 6336767. UTF-8 bodies in key order, no separator. */
final class TaskReplayExamples {
    private TaskReplayExamples() {}

    // be439:claimed - endpoint 547547066, mock 17920663, case 443507231, HTTP 200
    static final String CLAIMED = "{\"code\":0,\"msg\":\"操作成功\",\"data\":{\"attemptCount\":1,\"deadlineAt\":null,\"events\":[],\"executionId\":\"exec-461\",\"failureCode\":null,\"failureMessage\":null,\"finishedAt\":null,\"heartbeatAt\":1700000000000,\"maxAttempts\":2,\"nextAttemptTime\":1700000000000,\"plannedAt\":1700000000000,\"progressCurrent\":0,\"progressMessage\":null,\"progressRevision\":0,\"progressTotal\":0,\"resultRefId\":null,\"resultRefType\":null,\"resultSummary\":null,\"retryOriginExecutionId\":null,\"retryable\":false,\"scheduleVersion\":1,\"startedAt\":1700000000000,\"state\":\"RUNNING\",\"taskId\":\"task-461\"}}";

    // be439:execution - endpoint 547547066, mock 17920666, case 443507234, HTTP 200
    static final String EXECUTION = "{\"code\":0,\"msg\":\"操作成功\",\"data\":{\"attemptCount\":2,\"deadlineAt\":null,\"events\":[{\"actorId\":null,\"actorType\":null,\"attemptNo\":2,\"eventData\":\"{}\",\"eventId\":\"evt-439\",\"eventType\":\"SUCCEEDED\",\"executionId\":\"exec-461\",\"failureCode\":null,\"failureMessage\":null,\"fromState\":\"RUNNING\",\"occurredAt\":1700000070000,\"progressCurrent\":null,\"progressMessage\":null,\"progressTotal\":null,\"taskId\":\"task-461\",\"toState\":\"SUCCEEDED\"}],\"executionId\":\"exec-461\",\"failureCode\":null,\"failureMessage\":null,\"finishedAt\":1700000070000,\"heartbeatAt\":1700000070000,\"maxAttempts\":2,\"nextAttemptTime\":null,\"plannedAt\":1700000000000,\"progressCurrent\":0,\"progressMessage\":null,\"progressRevision\":1,\"progressTotal\":0,\"resultRefId\":\"asset-439-2\",\"resultRefType\":\"IMAGE_ASSET\",\"resultSummary\":\"{}\",\"retryOriginExecutionId\":null,\"retryable\":false,\"scheduleVersion\":1,\"startedAt\":1700000000000,\"state\":\"SUCCEEDED\",\"taskId\":\"task-461\"}}";

    // be461:forbidden - endpoint 547547063, mock 17920217, case 443505331, HTTP 403
    static final String FORBIDDEN = "{\"code\":720006,\"msg\":\"没有业务任务操作权限\"}";

    // be439:pending - endpoint 547547066, mock 17920662, case 443507230, HTTP 200
    static final String PENDING = "{\"code\":0,\"msg\":\"操作成功\",\"data\":{\"attemptCount\":0,\"deadlineAt\":null,\"events\":[],\"executionId\":\"exec-461\",\"failureCode\":null,\"failureMessage\":null,\"finishedAt\":null,\"heartbeatAt\":null,\"maxAttempts\":2,\"nextAttemptTime\":1700000000000,\"plannedAt\":1700000000000,\"progressCurrent\":0,\"progressMessage\":null,\"progressRevision\":0,\"progressTotal\":0,\"resultRefId\":null,\"resultRefType\":null,\"resultSummary\":null,\"retryOriginExecutionId\":null,\"retryable\":false,\"scheduleVersion\":1,\"startedAt\":null,\"state\":\"PENDING\",\"taskId\":\"task-461\"}}";

    // be439:retry - endpoint 547547066, mock 17920664, case 443507232, HTTP 200
    static final String RETRY = "{\"code\":0,\"msg\":\"操作成功\",\"data\":{\"attemptCount\":1,\"deadlineAt\":null,\"events\":[],\"executionId\":\"exec-461\",\"failureCode\":\"LEASE_EXPIRED\",\"failureMessage\":\"Execution lease expired\",\"finishedAt\":null,\"heartbeatAt\":1700000000000,\"maxAttempts\":2,\"nextAttemptTime\":1700000070000,\"plannedAt\":1700000000000,\"progressCurrent\":0,\"progressMessage\":null,\"progressRevision\":0,\"progressTotal\":0,\"resultRefId\":null,\"resultRefType\":null,\"resultSummary\":null,\"retryOriginExecutionId\":null,\"retryable\":true,\"scheduleVersion\":1,\"startedAt\":1700000000000,\"state\":\"RETRY_WAIT\",\"taskId\":\"task-461\"}}";

    // be439:running - endpoint 547547066, mock 17920665, case 443507233, HTTP 200
    static final String RUNNING = "{\"code\":0,\"msg\":\"操作成功\",\"data\":{\"attemptCount\":2,\"deadlineAt\":null,\"events\":[],\"executionId\":\"exec-461\",\"failureCode\":\"LEASE_EXPIRED\",\"failureMessage\":\"Execution lease expired\",\"finishedAt\":null,\"heartbeatAt\":1700000070000,\"maxAttempts\":2,\"nextAttemptTime\":1700000070000,\"plannedAt\":1700000000000,\"progressCurrent\":0,\"progressMessage\":null,\"progressRevision\":0,\"progressTotal\":0,\"resultRefId\":null,\"resultRefType\":null,\"resultSummary\":null,\"retryOriginExecutionId\":null,\"retryable\":true,\"scheduleVersion\":1,\"startedAt\":1700000000000,\"state\":\"RUNNING\",\"taskId\":\"task-461\"}}";

    // be439:task - endpoint 547547063, mock 17920667, case 443507235, HTTP 200
    static final String TASK = "{\"code\":0,\"msg\":\"操作成功\",\"data\":{\"activeExecution\":null,\"bizKey\":null,\"cancelledCount\":0,\"capabilities\":[\"PAUSE\",\"CANCEL\",\"MANUAL_RETRY\",\"PROGRESS\",\"RESCHEDULE\"],\"completedTime\":1700000070000,\"createTime\":1700000000000,\"description\":null,\"failedCount\":0,\"intervalSeconds\":null,\"lastExecuteTime\":1700000070000,\"lastExecutionId\":\"exec-461\",\"lastFailureCode\":null,\"lastFailureMessage\":null,\"missedCount\":0,\"nextPlanTime\":null,\"organizationId\":null,\"originExecutionId\":null,\"originTaskId\":null,\"ownerId\":\"1\",\"ownerType\":\"USER\",\"plannedCount\":1,\"priority\":0,\"progressCurrent\":0,\"progressMessage\":null,\"progressRevision\":1,\"progressTotal\":0,\"resultRefId\":\"asset-439-2\",\"resultRefType\":\"IMAGE_ASSET\",\"resultSummary\":\"{}\",\"scheduleEndTime\":null,\"scheduleStartTime\":null,\"scheduleVersion\":1,\"state\":\"COMPLETED\",\"subjectId\":\"channel-461\",\"subjectType\":\"CAMERA\",\"successCount\":1,\"taskId\":\"task-461\",\"taskMode\":\"ONCE\",\"taskName\":\"采集 461\",\"taskType\":\"IMAGE_COLLECTION\",\"updateTime\":1700000070000,\"version\":5}}";

    // be461:unauth - endpoint 547547063, mock 17920218, case 443503968, HTTP 401
    static final String UNAUTH = "{\"code\":401,\"msg\":\"未登录或 token 已过期\"}";

    static final String SHA256 = "b5d46db193120d2c6141b87cf62615c521453d13f8d1fa2ed7c150e085120565";
    static String bodies() {
        return CLAIMED + EXECUTION + FORBIDDEN + PENDING + RETRY + RUNNING + TASK + UNAUTH;
    }
}
