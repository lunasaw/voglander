package io.github.lunasaw.voglander.web.api.device.map;

import io.github.lunasaw.voglander.manager.domaon.dto.UserDTO;
import io.github.lunasaw.voglander.manager.service.AuthService;
import java.lang.reflect.Proxy;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import static org.hamcrest.Matchers.containsInAnyOrder;
import static org.hamcrest.Matchers.everyItem;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.startsWith;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class DeviceMapControllerTest {
    private static final String MAP = "/api/v1/device-map";

    @Test
    void servesClearlySeparatedSamplesWithoutKeyOrKnownRealDatum() throws Exception {
        var source = new SingleConnectionDataSource("jdbc:sqlite::memory:", true);
        try {
            var data = new JdbcTemplate(source);
            data.execute("CREATE TABLE tb_device (device_id TEXT PRIMARY KEY, name TEXT, status INTEGER)");
            data.execute("""
                CREATE TABLE tb_device_position (
                    id INTEGER PRIMARY KEY, device_id TEXT, longitude TEXT, latitude TEXT,
                    position_time TEXT, create_time TEXT
                )
                """);
            var admin = new UserDTO();
            admin.setId(1L);
            admin.setStatus(1);
            var auth = (AuthService) Proxy.newProxyInstance(AuthService.class.getClassLoader(),
                new Class<?>[]{AuthService.class}, (proxy, method, arguments) -> {
                    if ("getUserByToken".equals(method.getName())) {
                        return "admin".equals(arguments[0]) ? admin : null;
                    }
                    throw new UnsupportedOperationException(method.getName());
                });
            var map = MockMvcBuilders.standaloneSetup(new DeviceMapController(
                auth, data, new AmapBusinessSettings("", "", "", ""), "UNKNOWN", "")).build();

            map.perform(get(MAP)).andExpect(status().isForbidden());
            map.perform(get(MAP).header("Authorization", "Bearer admin"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.webKey").value(""))
                .andExpect(jsonPath("$.data.coordinateSystem").value("UNKNOWN"))
                .andExpect(jsonPath("$.data.devices.length()").value(0))
                .andExpect(jsonPath("$.data.sampleDevices.length()").value(6))
                .andExpect(jsonPath("$.data.sampleDevices[*].protocol",
                    containsInAnyOrder("GB28181", "GB28181", "GB28181", "ONVIF", "ONVIF", "ONVIF")))
                .andExpect(jsonPath("$.data.sampleDevices[*].coordinateSystem", everyItem(is("GCJ02"))))
                .andExpect(jsonPath("$.data.sampleDevices[*].deviceId", everyItem(startsWith("sample-map-"))))
                .andExpect(jsonPath("$.data.sampleDevices[*].name", everyItem(startsWith("模拟"))))
                .andExpect(jsonPath("$.data.sampleDevices[0].raw[0]").isNumber())
                .andExpect(jsonPath("$.data.sampleDevices[0].raw[1]").isNumber());
            assertEquals(0, data.queryForObject("SELECT COUNT(*) FROM tb_device", Integer.class));
            assertEquals(0, data.queryForObject("SELECT COUNT(*) FROM tb_device_position", Integer.class));

            data.update("INSERT INTO tb_device VALUES ('34020000001320000001', '正式设备', 1)");
            data.update("INSERT INTO tb_device_position VALUES (1, '34020000001320000001', '121.5', '31.24', '2026-12-08', '2026-12-08')");
            map.perform(get(MAP).header("Authorization", "Bearer admin"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.devices.length()").value(1))
                .andExpect(jsonPath("$.data.devices[0].deviceId").value("34020000001320000001"))
                .andExpect(jsonPath("$.data.devices[0].coordinateSystem").value("UNKNOWN"))
                .andExpect(jsonPath("$.data.sampleDevices.length()").value(6));
            map.perform(get(MAP + "/position-at").param("source", "sample-map-gb-01").param("millis", "1")
                    .header("Authorization", "Bearer admin"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data").doesNotExist());
        } finally {
            source.destroy();
        }
    }
}
