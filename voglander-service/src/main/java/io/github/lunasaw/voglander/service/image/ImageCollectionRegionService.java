package io.github.lunasaw.voglander.service.image;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import com.alibaba.fastjson2.JSON;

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
import io.github.lunasaw.voglander.manager.manager.ImageCollectionRegionBindingManager;
import io.github.lunasaw.voglander.service.tianyan.TianyanRegionCatalog;
import io.github.lunasaw.voglander.service.tianyan.TianyanRegionCatalog.AdministrativeRegion;

/** Same administrative directory as Tianyan, no shared grants or synthetic-camera binding. */
@Service
public class ImageCollectionRegionService {
    private static final String IDENTITY_FORMAT = "@identity-v1";
    private static final int MAX_BINDINGS = 256;
    private static final String ID = "[A-Za-z0-9][A-Za-z0-9_.:-]{0,127}";
    private final TianyanRegionCatalog catalog;
    private final DeviceManager devices;
    private final DeviceChannelManager channels;
    private final Map<CameraId, Snapshot> legacyBindings;
    private final ImageCollectionRegionBindingManager bindingManager;

    public ImageCollectionRegionService(TianyanRegionCatalog catalog, DeviceManager devices, DeviceChannelManager channels,
        ImageCollectionRegionBindingManager bindingManager,
        @Value("${voglander.image.collection.region-bindings-version:}") String bindingVersion,
        @Value("${voglander.image.collection.region-bindings:}") String configuredBindings) {
        this.catalog = catalog;
        this.devices = devices;
        this.channels = channels;
        this.bindingManager = bindingManager;
        this.legacyBindings = parseBindings(bindingVersion, configuredBindings);
    }

    public record Directory<T>(String regionVersion, List<T> items, String catalogIdentity) {
        public Directory(String regionVersion, List<T> items) { this(regionVersion, items, null); }
    }
    public record Camera(String deviceId, String deviceName, String channelId, String channelName,
                         String protocol, String regionCode) {}
    public record Snapshot(String regionCode, String regionVersion, List<String> lineage) {}
    public record Binding(String deviceId, String channelId, String regionCode) {}
    public record Settings(String regionVersion, long revision, String source, List<Binding> bindings, String catalogIdentity) {
        public Settings(String regionVersion, long revision, String source, List<Binding> bindings) {
            this(regionVersion, revision, source, bindings, null);
        }
    }
    public record Replacement(String regionVersion, Long revision, List<Binding> bindings, String catalogIdentity) {
        public Replacement(String regionVersion, Long revision, List<Binding> bindings) {
            this(regionVersion, revision, bindings, null);
        }
    }

    private record StoredBindings(String identity, List<Binding> bindings) {}

    private List<Binding> currentBindings(ImageCollectionRegionBindingManager.Revision row) {
        if (IDENTITY_FORMAT.equals(row.regionVersion())) {
            var saved = JSON.parseObject(row.contents(), StoredBindings.class);
            return catalog.bindingIdentity().equals(saved.identity()) ? saved.bindings() : List.of();
        }
        // This version is reserved by the loader and cannot be supplied by an external file.
        if (catalog.hasReservedFixtureVersion() && catalog.version().equals(row.regionVersion())) {
            return JSON.parseArray(row.contents(), Binding.class);
        }
        return List.of();
    }
    private record CameraId(String deviceId, String channelId) {}

    public Settings settings() {
        var row = bindingManager.current();
        if (row.revision() == 0) {
            var legacy = legacyBindings.entrySet().stream()
                .map(e -> new Binding(e.getKey().deviceId(), e.getKey().channelId(), e.getValue().regionCode())).toList();
            return new Settings(catalog.version(), 0, legacy.isEmpty() ? "NONE" : "LEGACY", sorted(legacy), catalog.bindingIdentity());
        }
        var items = currentBindings(row);
        return new Settings(catalog.version(), row.revision(), "DATABASE", sorted(items), catalog.bindingIdentity());
    }

    public Settings replace(Replacement replacement) {
        if (replacement == null || replacement.revision() == null || replacement.revision() < 0
            || replacement.revision() >= 9_007_199_254_740_991L
            || replacement.bindings() == null || replacement.bindings().size() > MAX_BINDINGS) {
            throw error("请提供区划绑定、目录版本和有效修订号");
        }
        requireVersion(replacement.regionVersion());
        if (!replacement.bindings().isEmpty()
            && !catalog.bindingIdentity().equals(replacement.catalogIdentity())) {
            throw new ServiceException(409, "目录身份已变化，请重新加载并确认绑定");
        }
        var seen = new HashMap<CameraId, Snapshot>();
        for (Binding item : replacement.bindings()) {
            if (item == null || !validId(item.deviceId()) || !validId(item.channelId())) {
                throw error("机位编码格式无效");
            }
            requireRegion(item.regionCode(), replacement.regionVersion());
            var camera = new CameraId(item.deviceId(), item.channelId());
            if (seen.putIfAbsent(camera, snapshotFor(item.regionCode())) != null) {
                throw error("设备与通道不能重复绑定");
            }
            var device = devices.getDtoByDeviceId(item.deviceId());
            var channel = channels.getDtoByDeviceId(item.deviceId(), item.channelId());
            if (device == null || !Objects.equals(item.deviceId(), device.getDeviceId()) || channel == null
                || !Objects.equals(item.deviceId(), channel.getDeviceId())
                || !Objects.equals(item.channelId(), channel.getChannelId())) {
                throw error("设备与通道不存在或不匹配");
            }
        }
        var bindings = sorted(replacement.bindings());
        if (!bindingManager.replace(replacement.revision(), IDENTITY_FORMAT,
            JSON.toJSONString(new StoredBindings(catalog.bindingIdentity(), bindings)))) {
            throw new ServiceException(409, "机位区划绑定已更新，请重新加载");
        }
        return new Settings(catalog.version(), replacement.revision() + 1, "DATABASE", bindings, catalog.bindingIdentity());
    }

    private Map<CameraId, Snapshot> activeBindings() {
        var row = bindingManager.current();
        if (row.revision() == 0) return legacyBindings;
        var result = new HashMap<CameraId, Snapshot>();
        for (var item : currentBindings(row)) {
            result.put(new CameraId(item.deviceId(), item.channelId()), snapshotFor(item.regionCode()));
        }
        return result;
    }

    private Snapshot snapshotFor(String regionCode) {
        return new Snapshot(regionCode, catalog.version(), catalog.administrativeLineage(regionCode));
    }

    private static List<Binding> sorted(List<Binding> bindings) {
        return bindings.stream().sorted(Comparator.comparing(Binding::deviceId).thenComparing(Binding::channelId)).toList();
    }

    private static boolean validId(String value) {
        return value != null && value.matches(ID);
    }

    public Directory<AdministrativeRegion> directory(String parentCode, String version) {
        if (version != null) requireVersion(version);
        if (parentCode != null) requireRegion(parentCode, catalog.version());
        return new Directory<>(catalog.version(), catalog.administrativeChildren(parentCode), catalog.bindingIdentity());
    }

    public Directory<Camera> candidates(String regionCode, String version) {
        requireRegion(regionCode, version);
        var result = new ArrayList<Camera>();
        activeBindings().entrySet().stream().filter(e -> e.getValue().lineage().contains(regionCode))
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
        return new Directory<>(catalog.version(), List.copyOf(result), catalog.bindingIdentity());
    }

    /** Rule dispatch reads the same explicit assignments but checks fresh inventory in its own store. */
    List<BoundCamera> boundCameras(String regionCode, String version) {
        requireRegion(regionCode, version);
        return activeBindings().entrySet().stream().filter(e -> e.getValue().lineage().contains(regionCode))
            .map(e -> new BoundCamera(e.getKey().deviceId(), e.getKey().channelId()))
            .sorted(Comparator.comparing(BoundCamera::deviceId).thenComparing(BoundCamera::channelId)).toList();
    }

    record BoundCamera(String deviceId, String channelId) {}

    public Snapshot snapshot(String deviceId, String channelId, String regionCode, String version) {
        requireRegion(regionCode, version);
        Snapshot binding = activeBindings().get(new CameraId(deviceId, channelId));
        if (binding == null || !binding.lineage().contains(regionCode)) {
            throw error("该机位未绑定到当前区划");
        }
        return binding;
    }

    public List<TianyanRegionCatalog.RegionLabel> historyPath(String knownCode) {
        return catalog.administrativePath(knownCode);
    }

    /** Historical queries use persisted version + ancestor rows, never the new tree. */
    public void requireHistoryRegion(String code, String version) {
        if (catalog.version().equals(version)) requireRegion(code, version);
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
        if (!StringUtils.hasText(config) || !catalog.hasReservedFixtureVersion() || !catalog.version().equals(bindingVersion)) return Map.of();
        if (config.length() > 70_000) {
            throw new IllegalArgumentException("图像采集机位区划绑定配置超长");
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
