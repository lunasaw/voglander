package io.github.lunasaw.voglander.common.constant.task;

/** Shared constants for the durable business-task engine. */
public final class TaskConstant {

    public static final String PRIVATE_VISION_PLUGIN_TYPE = "VISION_PLUGIN";

    /** Reserved for the dedicated, site/owner-scoped vision path, not the legacy task center. */
    public static boolean isPrivateVisionPluginType(String taskType) {
        return taskType != null && PRIVATE_VISION_PLUGIN_TYPE.equalsIgnoreCase(taskType.strip());
    }

    /** Domain handlers remain available to the worker, independently of public task permissions. */
    public static final String IPTV_SYNC = "IPTV_SYNC";
    public static final String RECORDING_PLAN = "RECORDING_PLAN";
    public static final String RECORDING_CLEANUP = "RECORDING_CLEANUP";
    public static final java.util.Set<String> DOMAIN_ONLY_TYPES = java.util.Set.of(IPTV_SYNC, RECORDING_PLAN, RECORDING_CLEANUP);

    public static boolean isDomainOnly(String type) {
        return type != null && DOMAIN_ONLY_TYPES.contains(type.strip().toUpperCase(java.util.Locale.ROOT));
    }

    public static final String DATA_EXPORT = "DATA_EXPORT";
    public static final String DEVICE_CSV = "DEVICE_CSV";
    public static final String DEVICE_CSV_SUBJECT = "devices";

    /** Only this precise subject is private. Historical DATA_EXPORT tasks keep their old behavior. */
    public static boolean isDeviceExport(String type, String subjectType) {
        return DATA_EXPORT.equals(type) && DEVICE_CSV.equals(subjectType);
    }

    public static final String VISION_PLUGIN_FLOW_KEY = "VISION_PLUGIN_FLOW";
    public static final String VISION_TEMPLATE_KEY = "VISION_PERSON_TEMPLATE";
    public static final String VISION_TEMPLATE_TASK_PREFIX = "btask_vp_";

    public static boolean isTemplatePipeline(String type, String bizKey) {
        return "VISION_PIPELINE".equals(type) && VISION_TEMPLATE_KEY.equals(bizKey);
    }

    /** Both domains share the existing private frame/SSE namespace, never its authorization. */
    public static boolean isPrivatePipeline(String type, String bizKey) {
        return isTemplatePipeline(type, bizKey) || ("VISION_PIPELINE".equals(type) && VISION_PLUGIN_FLOW_KEY.equals(bizKey));
    }

    public static final String TASK_ID_PREFIX = "btask_";
    public static final String EXECUTION_ID_PREFIX = "bexec_";
    public static final String EVENT_ID_PREFIX = "bevt_";

    public static final String SCHEDULE_LOCK_PREFIX = "biz:task:schedule:";
    public static final String EXECUTION_LOCK_PREFIX = "biz:task:execution:";

    public static final String EXECUTOR_BEAN_NAME = "businessTaskExecutor";

    public static final String SSE_TASK_STATE = "business.task.state";
    public static final String SSE_TASK_PROGRESS = "business.task.progress";
    public static final String SSE_EXECUTION_STATE = "business.task.execution-state";

    public static final String PERMISSION_QUERY = "Task:Query";
    public static final String PERMISSION_CONTROL = "Task:Control";

    public static final int DEFAULT_SCAN_BATCH = 100;
    public static final int DEFAULT_CATCHUP_BATCH = 100;
    public static final int DEFAULT_MAX_PLANNED_COUNT = 10000;
    public static final int DEFAULT_MAX_SCHEDULE_DURATION_DAYS = 365;
    public static final int DEFAULT_MAX_PAYLOAD_BYTES = 64 * 1024;
    public static final int DEFAULT_MAX_EVENT_DATA_BYTES = 8 * 1024;
    public static final int DEFAULT_LEASE_SECONDS = 90;
    public static final int DEFAULT_ALLOWED_DELAY_SECONDS = 30;
    public static final int DEFAULT_EXECUTOR_CORE_SIZE = 4;
    public static final int DEFAULT_EXECUTOR_MAX_SIZE = 16;
    public static final int DEFAULT_EXECUTOR_QUEUE_CAPACITY = 500;
    public static final int DEFAULT_EXECUTOR_SHUTDOWN_AWAIT_SECONDS = 30;
    public static final int DEFAULT_RETRY_INITIAL_DELAY_SECONDS = 2;
    public static final int DEFAULT_RETRY_MAX_DELAY_SECONDS = 30;
    public static final long DEFAULT_PROGRESS_MIN_INTERVAL_MS = 500L;

    private TaskConstant() {
    }
}
