package io.github.lunasaw.voglander.manager.manager;

import io.github.lunasaw.voglander.common.domain.AjaxResult;
import io.github.lunasaw.voglander.manager.service.AuthService;
import io.github.lunasaw.voglander.repository.device.DevicePositionQueryStore;
import io.github.lunasaw.voglander.service.image.ImageCollectionRegionService;
import io.github.lunasaw.voglander.service.tianyan.TianyanRegionCatalog;
import io.github.lunasaw.voglander.web.api.device.map.AmapBusinessSettings;
import io.github.lunasaw.voglander.web.api.device.map.DeviceMapController;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;

/** Explicit client API. The host supplies the current application bean. */
public abstract class LegacyDeviceMapController {
    private final DeviceMapController target;

    protected LegacyDeviceMapController(AuthService auth, JdbcTemplate jdbc,
            AmapBusinessSettings settings, ImageCollectionRegionService bindings,
            TianyanRegionCatalog catalog, String datum, String configured) {
        var positions = new DevicePositionQueryManager(new DevicePositionQueryStore(jdbc));
        target = new DeviceMapController(auth, positions, settings, bindings, catalog, datum, configured);
    }

    public AjaxResult<DeviceMapController.Pin> at(String key, String key2, long millis) {
        return target.at(key, key2, millis);
    }

    public ResponseEntity<AjaxResult<Void>> forbidden() {
        return target.forbidden();
    }

    public AjaxResult<DeviceMapController.Overview> overview(String key) {
        return target.overview(key);
    }
}
