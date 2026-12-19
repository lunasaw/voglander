package io.github.lunasaw.voglander.service.export;

import io.github.lunasaw.voglander.common.exception.ServiceException;
import io.github.lunasaw.voglander.common.exception.ServiceExceptionEnum;
import io.github.lunasaw.voglander.service.task.BusinessTaskProperties;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import lombok.Getter;
import lombok.Setter;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;
import org.springframework.validation.annotation.Validated;

@Component
@Validated
@ConfigurationProperties(prefix = "voglander.device-export")
public class DeviceExportProperties {
    @Getter @Setter
    private boolean enabled;
    @Getter @Setter
    @Min(1) @Max(100_000)
    private int maxRows = 100_000;
    @Getter @Setter
    @Min(27) @Max(8_388_608)
    private int maxBytes = 8_388_608;
    @Getter @Setter
    @Min(1) @Max(24)
    private int retentionHours = 24;

    private final BusinessTaskProperties tasks;
    private final boolean runtimeEnabled;

    public DeviceExportProperties(BusinessTaskProperties tasks,
        @Value("${voglander.task.runtime-enabled:false}") String runtimeEnabled) {
        this.tasks = tasks;
        this.runtimeEnabled = "true".equalsIgnoreCase(runtimeEnabled);
    }

    void requireEnabled() {
        if (!enabled) throw new ServiceException(ServiceExceptionEnum.TASK_HANDLER_FAILED);
    }

    void requireRuntime() {
        requireEnabled();
        if (!tasks.isEnabled() || !runtimeEnabled) throw new ServiceException(ServiceExceptionEnum.TASK_HANDLER_FAILED);
    }
}
