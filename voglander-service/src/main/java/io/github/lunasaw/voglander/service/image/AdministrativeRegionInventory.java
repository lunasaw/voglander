package io.github.lunasaw.voglander.service.image;

import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;

import io.github.lunasaw.voglander.common.constant.image.ImageConstant;
import io.github.lunasaw.voglander.common.exception.ServiceException;
import io.github.lunasaw.voglander.manager.manager.DevicePositionQueryManager;
import io.github.lunasaw.voglander.manager.manager.UserManager;
import io.github.lunasaw.voglander.service.tianyan.TianyanRegionCatalog;
import io.github.lunasaw.voglander.service.tianyan.TianyanRegionCatalog.RegionLabel;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;

@Service
@ConditionalOnProperty(name = "voglander.administrative-regions.enabled", havingValue = "true")
public class AdministrativeRegionInventory {
    private final TianyanRegionCatalog catalog;
    private final ImageCollectionRegionService bindings;
    private final DevicePositionQueryManager positions;
    private final UserManager users;
    private final boolean available;

    public AdministrativeRegionInventory(TianyanRegionCatalog catalog, ImageCollectionRegionService bindings,
        DevicePositionQueryManager positions, UserManager users,
        @Value("${voglander.device-map.enabled:false}") boolean mapEnabled,
        @Value("${voglander.image.enabled:true}") boolean imageEnabled) {
        this.catalog = catalog;
        this.bindings = bindings;
        this.positions = positions;
        this.users = users;
        available = mapEnabled && imageEnabled;
    }

    public record Camera(String deviceId, String channelId, String regionCode) {}
    public record Inventory(String regionVersion, String catalogIdentity, long bindingRevision, List<RegionLabel> path,
                            List<String> mapDeviceIds, boolean mapWindowFull, List<Camera> cameras) {}

    public Inventory read(long actor, String code, String version, String identity) {
        if (actor != 1 || !users.hasEnabledUserGrant(actor, ImageConstant.PERMISSION_COLLECTION_CREATE)) {
            throw new ServiceException(403, "无权限执行此操作");
        }
        if (!available) throw new ServiceException(503, "区划查询暂不可用");
        if (code == null || !code.matches("[0-9]{6}") || version == null || version.isBlank()
            || identity == null || identity.isBlank()) throw invalid();
        if (!version.equals(catalog.version()) || !identity.equals(catalog.bindingIdentity())) throw stale();
        if (catalog.administrativeRegion(code) == null) throw invalid();

        // The map operates on devices. A device with conflicting channel assignments has no unique map region.
        var before = bindings.settings();
        var assigned = new HashMap<String, Set<String>>();
        for (var item : before.bindings()) {
            assigned.computeIfAbsent(item.deviceId(), ignored -> new HashSet<>()).add(item.regionCode());
        }
        var devices = new TreeSet<String>();
        var window = positions.overview((id, deviceExtend, positionExtend) -> false);
        for (var position : window) {
            var codes = new HashSet<>(assigned.getOrDefault(position.deviceId(), Set.of()));
            if (position.onvifId() != null) codes.addAll(assigned.getOrDefault(position.onvifId(), Set.of()));
            if (codes.size() == 1 && catalog.administrativeLineage(codes.iterator().next()).contains(code)) {
                devices.add(position.deviceId());
            }
        }
        var cameras = bindings.candidates(code, version).items().stream()
            .map(row -> new Camera(row.deviceId(), row.channelId(), row.regionCode())).toList();
        // A revision is monotonic. Never mix a previous map binding and newer candidate selection.
        if (!before.equals(bindings.settings())) throw stale();
        return new Inventory(version, identity, before.revision(), catalog.administrativePath(code),
            List.copyOf(devices), window.size() >= 500, cameras);
    }

    private static ServiceException stale() {
        return new ServiceException(409, "目录或绑定已变化，请重新查询");
    }

    private static ServiceException invalid() {
        return new ServiceException(400, "区划查询参数无效");
    }
}
