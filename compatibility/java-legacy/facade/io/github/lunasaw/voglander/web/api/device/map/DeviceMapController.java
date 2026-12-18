package io.github.lunasaw.voglander.web.api.device.map;

import io.github.lunasaw.voglander.manager.manager.LegacyDeviceMapController;
import io.github.lunasaw.voglander.manager.service.AuthService;
import io.github.lunasaw.voglander.service.image.ImageCollectionRegionService;
import io.github.lunasaw.voglander.service.tianyan.TianyanRegionCatalog;
import org.springframework.jdbc.core.JdbcTemplate;

public class DeviceMapController extends LegacyDeviceMapController {
    public DeviceMapController(AuthService auth, JdbcTemplate jdbc,
            AmapBusinessSettings settings, ImageCollectionRegionService bindings,
            TianyanRegionCatalog catalog, String datum, String configured) {
        super(auth, jdbc, settings, bindings, catalog, datum, configured);
    }
}
