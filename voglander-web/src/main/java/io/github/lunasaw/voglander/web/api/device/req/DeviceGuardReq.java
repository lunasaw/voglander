package io.github.lunasaw.voglander.web.api.device.req;

import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;

public record DeviceGuardReq(@NotNull @Pattern(regexp = "[0-9]{20}") String deviceId, @NotNull Boolean armed,
                             @Pattern(regexp = "[0-9]{20}") String channelId) {}
