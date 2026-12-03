package io.github.lunasaw.voglander.web.api.ptz.domain;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import lombok.Data;

@Data
public class PresetReq {
    @NotBlank private String  deviceId;
    @NotBlank private String  channelId;
    /** SET / GOTO / DEL */
    @NotBlank @Pattern(regexp = "SET|GOTO|DEL") private String action;
    @NotNull @Min(1) @Max(255) private Integer presetId;
}
