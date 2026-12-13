package io.github.lunasaw.voglander.web.api.task.req;

import java.io.Serializable;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;

/** Manual retry creates a new task and leaves the source task unchanged. */
@Data
public class BusinessTaskRetryReq implements Serializable {
    private static final long serialVersionUID = 1L;

    @Schema(description = "原任务的失败执行 ID，不能为空白。", requiredMode = Schema.RequiredMode.REQUIRED)
    private String executionId;

    @Schema(description = "重试幂等键，限 1 至 128 个可见 ASCII 字符。同一所有者和任务类型下，同键同内容返回已受理任务，不同内容返回冲突。",
        requiredMode = Schema.RequiredMode.REQUIRED)
    private String idempotencyKey;

    @Schema(description = "兼容字段，人工重试不使用客户端版本。服务端重新核对原任务状态和版本。")
    private Integer expectedVersion;

    private String reason;
}
