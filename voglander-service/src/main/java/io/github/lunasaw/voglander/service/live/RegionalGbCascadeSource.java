package io.github.lunasaw.voglander.service.live;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;

import io.github.lunasaw.voglander.common.enums.DeviceAgreementEnum;
import io.github.lunasaw.voglander.intergration.wrapper.gb28181.cascade.CascadeLiveSource;
import io.github.lunasaw.voglander.manager.cluster.RegionalMediaAdmissions;
import io.github.lunasaw.voglander.manager.domaon.dto.cascade.CascadeChannelDTO;
import io.github.lunasaw.voglander.service.live.dto.LiveStartDTO;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

@Component
@RequiredArgsConstructor
public class RegionalGbCascadeSource implements CascadeLiveSource {
    private final RegionalMediaAdmissions admissions;
    private final MediaPlayService playback;

    @Override public boolean supports(Integer type) {
        return type != null && (type.equals(DeviceAgreementEnum.GB28181_IPC.getType())
            || type.equals(DeviceAgreementEnum.GB28181_NVR.getType()));
    }

    @Override public Stream acquire(CascadeChannelDTO channel) {
        var dto = request(channel);
        return admissions.governed(channel.getLocalDeviceId())
            ? playback.startRegionalGbCascade(dto, null, null)
            : playback.startGbCascadeLive(dto);
    }

    @Override public boolean routesNativeArchive() { return true; }

    @Override public boolean supportsNativeArchive(Integer type, String deviceId) { return supports(type); }

    @Override public Stream acquireNativeArchive(CascadeChannelDTO channel, Instant start, Instant end) {
        // 无偏移量的字符串按 UTC 解析，保持上级给出的绝对时刻。
        return playback.startGbCascadeArchive(request(channel), LocalDateTime.ofInstant(start, ZoneOffset.UTC).toString(),
            LocalDateTime.ofInstant(end, ZoneOffset.UTC).toString());
    }

    @Override public Stream acquireNativeArchive(CascadeChannelDTO channel, Instant start, Instant end, ArchiveOptions options) {
        return playback.startGbCascadeArchive(request(channel), LocalDateTime.ofInstant(start, ZoneOffset.UTC).toString(),
            LocalDateTime.ofInstant(end, ZoneOffset.UTC).toString(), options);
    }

    private static LiveStartDTO request(CascadeChannelDTO channel) {
        var dto = new LiveStartDTO();
        dto.setDeviceId(channel.getLocalDeviceId());
        dto.setChannelId(channel.getLocalChannelId());
        dto.setStreamMode("UDP");
        return dto;
    }
}
