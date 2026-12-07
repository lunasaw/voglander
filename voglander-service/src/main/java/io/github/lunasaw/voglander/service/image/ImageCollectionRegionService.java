package io.github.lunasaw.voglander.service.image;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import io.github.lunasaw.voglander.common.constant.device.DeviceConstant;
import io.github.lunasaw.voglander.common.enums.DeviceAgreementEnum;
import io.github.lunasaw.voglander.common.enums.DeviceProtocolEnum;
import io.github.lunasaw.voglander.common.exception.ServiceException;
import io.github.lunasaw.voglander.common.exception.ServiceExceptionEnum;
import io.github.lunasaw.voglander.manager.manager.DeviceChannelManager;
import io.github.lunasaw.voglander.manager.manager.DeviceManager;
import io.github.lunasaw.voglander.service.tianyan.TianyanRegionCatalog;
import io.github.lunasaw.voglander.service.tianyan.TianyanRegionCatalog.AdministrativeRegion;

/** Same administrative directory as Tianyan, no shared grants or synthetic-camera binding. */
@Service
public class ImageCollectionRegionService {
    private static final int MAX_BINDINGS = 256;
    private static final String ID = "[A-Za-z0-9][A-Za-z0-9_.:-]{0,127}";
    private final TianyanRegionCatalog catalog;
    private final DeviceManager devices;
    private final DeviceChannelManager channels;
    private final Map<CameraId, Snapshot> bindings;

    public ImageCollectionRegionService(TianyanRegionCatalog catalog, DeviceManager devices, DeviceChannelManager channels,
        @Value("${voglander.image.collection.region-bindings-version:}") String bindingVersion,
        @Value("${voglander.image.collection.region-bindings:}") String configuredBindings) {
        this.catalog = catalog;
        this.devices = devices;
        this.channels = channels;
        this.bindings = parseBindings(bindingVersion, configuredBindings);
    }

    public record Directory<T>(String regionVersion, List<T> items) {}
    public record Camera(String deviceId, String deviceName, String channelId, String channelName,
                         String protocol, String regionCode) {}
    public record Snapshot(String regionCode, String regionVersion, List<String> lineage) {}
    private record CameraId(String deviceId, String channelId) {}

    public Directory<AdministrativeRegion> directory(String parentCode, String version) {
        if (version != null) requireVersion(version);
        if (parentCode != null) requireRegion(parentCode, catalog.version());
        return new Directory<>(catalog.version(), catalog.administrativeChildren(parentCode));
    }

    public Directory<Camera> candidates(String regionCode, String version) {
        requireRegion(regionCode, version);
        var result = new ArrayList<Camera>();
        bindings.entrySet().stream().filter(e -> e.getValue().lineage().contains(regionCode))
            .sorted(Comparator.comparing((Map.Entry<CameraId, Snapshot> e) -> e.getKey().deviceId())
                .thenComparing(e -> e.getKey().channelId()))
            .forEach(e -> {
                CameraId id = e.getKey();
                var device = devices.getDtoByDeviceId(id.deviceId());
                if (device == null || !online(device.getStatus())) return;
                var channel = channels.getDtoByDeviceId(id.deviceId(), id.channelId());
                if (channel == null || !Objects.equals(id.deviceId(), channel.getDeviceId()) || !online(channel.getStatus())) return;
                DeviceAgreementEnum type = DeviceAgreementEnum.getByType(device.getType());
                DeviceProtocolEnum protocol = type == null ? null : DeviceProtocolEnum.getByType(type.getProtocol());
                result.add(new Camera(id.deviceId(), name(device.getName(), id.deviceId()), id.channelId(),
                    name(channel.getName(), id.channelId()), protocol == null ? null : protocol.getCode(), e.getValue().regionCode()));
            });
        return new Directory<>(catalog.version(), List.copyOf(result));
    }

    public Snapshot snapshot(String deviceId, String channelId, String regionCode, String version) {
        requireRegion(regionCode, version);
        Snapshot binding = bindings.get(new CameraId(deviceId, channelId));
        if (binding == null || !binding.lineage().contains(regionCode)) {
            throw error("该机位未绑定到当前区划");
        }
        return binding;
    }

    public void requireRegion(String code, String version) {
        requireVersion(version);
        if (code == null || !code.matches("[0-9]{6}") || catalog.administrativeRegion(code) == null) {
            throw error("区划代码不在当前目录中");
        }
    }

    private void requireVersion(String version) {
        if (!catalog.version().equals(version)) throw new ServiceException(409, "区划版本不一致，请重新加载行政区划");
    }

    static boolean hasSelection(String code, String version) {
        if (code == null && version == null) return false;
        if (code == null || !code.matches("[0-9]{6}") || version == null || !version.matches("[A-Za-z0-9][A-Za-z0-9._-]{0,31}")) {
            throw error("regionCode 和 regionVersion 必须同时填写，并且格式有效");
        }
        return true;
    }

    private Map<CameraId, Snapshot> parseBindings(String bindingVersion, String config) {
        if (!StringUtils.hasText(config)) return Map.of();
        if (!catalog.version().equals(bindingVersion) || config.length() > 70_000) {
            throw new IllegalArgumentException("图像采集机位绑定必须使用当前区划目录版本");
        }
        var result = new HashMap<CameraId, Snapshot>();
        String[] entries = config.split(",", -1);
        if (entries.length > MAX_BINDINGS) throw new IllegalArgumentException("图像采集机位区划绑定数量超限");
        for (String entry : entries) {
            String[] parts = entry.strip().split("[/=]", -1);
            if (parts.length != 3 || !parts[0].matches(ID) || !parts[1].matches(ID) || !parts[2].matches("[0-9]{6}")) {
                throw new IllegalArgumentException("图像采集机位区划绑定格式无效");
            }
            List<String> lineage = catalog.administrativeLineage(parts[2]);
            if (lineage.isEmpty() || result.putIfAbsent(new CameraId(parts[0], parts[1]),
                new Snapshot(parts[2], bindingVersion, lineage)) != null) {
                throw new IllegalArgumentException("图像采集机位区划绑定未知或重复");
            }
        }
        return Map.copyOf(result);
    }

    private static ServiceException error(String message) {
        return new ServiceException(ServiceExceptionEnum.PARAM_ERROR.getCode(), message);
    }

    private static boolean online(Integer state) {
        return state != null && state.intValue() == DeviceConstant.Status.ONLINE;
    }

    private static String name(String value, String fallback) {
        return StringUtils.hasText(value) ? value : fallback;
    }
}
