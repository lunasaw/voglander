package io.github.lunasaw.voglander.web.api.device.map;

import io.github.lunasaw.voglander.common.constant.device.StartupExampleIdentity;
import io.github.lunasaw.voglander.manager.domaon.dto.UserDTO;
import io.github.lunasaw.voglander.manager.service.AuthService;
import io.github.lunasaw.voglander.service.image.ImageCollectionRegionService;
import io.github.lunasaw.voglander.service.tianyan.TianyanRegionCatalog;
import io.github.lunasaw.voglander.web.config.StartupOfflineDeviceExamples;
import java.lang.reflect.Proxy;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.core.io.ClassPathResource;
import io.github.lunasaw.voglander.manager.manager.DevicePositionQueryManager;
import io.github.lunasaw.voglander.repository.device.DevicePositionQueryStore;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import static io.github.lunasaw.voglander.web.config.StartupOfflineDeviceInitializerTest.initializer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.hamcrest.Matchers.containsInAnyOrder;
import static org.hamcrest.Matchers.everyItem;
import static org.hamcrest.Matchers.is;
import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class DeviceMapControllerTest {
    @TempDir Path dir;
    private static final String MAP = "/api/v1/device-map";
    private static final String ADMIN = "Bearer admin";

    @Test
    void mapUsesTheSamePersistedInventoryIdsAndKnownPositionReports() throws Exception {
        try (var source = database()) {
            var data = new JdbcTemplate(source);
            var controller = controller(data, "fixture=" + StartupExampleIdentity.GB_DEVICE_IDS.get(0));
            var map = MockMvcBuilders.standaloneSetup(controller).build();
            map.perform(get(MAP)).andExpect(status().isForbidden());
            map.perform(get(MAP).header("Authorization", ADMIN))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.webKey").value(""))
                .andExpect(jsonPath("$.data.devices.length()").value(0))
                .andExpect(jsonPath("$.data.sampleDevices").doesNotExist());

            var seed = initializer(data);
            seed.seed();
            seed.seed();
            map.perform(get(MAP).header("Authorization", ADMIN))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.coordinateSystem").value("UNKNOWN"))
                .andExpect(jsonPath("$.data.devices.length()").value(6))
                .andExpect(jsonPath("$.data.devices[*].protocol",
                    containsInAnyOrder("GB28181", "GB28181", "GB28181", "ONVIF", "ONVIF", "ONVIF")))
                .andExpect(jsonPath("$.data.devices[*].coordinateSystem", everyItem(is("GCJ02"))))
                .andExpect(jsonPath("$.data.devices[*].startupExample", everyItem(is(true))))
                .andExpect(jsonPath("$.data.devices[*].regionPath[0].code", everyItem(is("310000"))))
                .andExpect(jsonPath("$.data.devices[0].regionPath[1].code").value("310101"))
                .andExpect(jsonPath("$.data.devices[0].startupHistory[0].kind").value("REGISTER"))
                .andExpect(jsonPath("$.data.devices[3].startupHistory[0].kind").value("DISCOVERY"));

            Map<String, String> rows = data.query("""
                SELECT d.device_id, p.longitude, p.latitude FROM tb_device d
                JOIN tb_device_position p ON d.device_id=p.device_id
                """, (rs, n) -> Map.entry(rs.getString(1), rs.getString(2) + "," + rs.getString(3)))
                .stream().collect(Collectors.toUnmodifiableMap(Map.Entry::getKey, Map.Entry::getValue));
            assertEquals(6, rows.size());
            var pins = controller.overview(ADMIN).getData().devices();
            assertEquals(rows.keySet(), pins.stream().map(DeviceMapController.Pin::deviceId).collect(Collectors.toUnmodifiableSet()));
            for (var pin : pins) {
                assertEquals(0, pin.status());
                var raw = rows.get(pin.deviceId()).split(",");
                assertArrayEquals(new double[]{Double.parseDouble(raw[0]), Double.parseDouble(raw[1])}, pin.raw());
                assertEquals(Instant.parse(pin.reportedAt()), Instant.parse(pin.receivedAt()));
                assertTrue(Instant.parse(pin.reportedAt()).isBefore(Instant.parse(pin.startupHistory().get(pin.startupHistory().size() - 1).at())));
                if ("ONVIF".equals(pin.protocol())) {
                    assertEquals("onvif-" + pin.onvifId(), pin.deviceId());
                    assertEquals(1, count(data, "SELECT COUNT(*) FROM tb_onvif_device WHERE id=?", pin.onvifId()));
                } else {
                    assertTrue(StartupExampleIdentity.gbDevice(pin.deviceId()));
                    assertNull(pin.onvifId());
                }
            }
            // A seeded position must never become historical evidence merely by configuring a binding.
            map.perform(get(MAP + "/position-at").param("source", "fixture").param("millis", "1770000000000")
                    .header("Authorization", ADMIN))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data").doesNotExist());
        }
    }

    @Test
    void upgradingAddsMissingPositionsOncePreservingOperatorDataAndUnknownRealDatum() {
        try (var source = database()) {
            var data = new JdbcTemplate(source);
            initializer(data).seed();
            // Recreate the exact shape of a previous version: offline assets migrated already, no location migration.
            data.update("DELETE FROM tb_business_setting_kv WHERE setting_key = 'bootstrap.startupDeviceExampleLocations.v1'");
            data.update("DELETE FROM tb_device_position");
            String deleted = StartupExampleIdentity.GB_DEVICE_IDS.get(0);
            String manual = StartupExampleIdentity.GB_DEVICE_IDS.get(1);
            data.update("DELETE FROM tb_device WHERE device_id=?", deleted);
            location(data, manual);
            String realGb = "34020000001320001001";
            String realOnvif = "onvif-existing";
            data.update("""
                INSERT INTO tb_device (device_id, type, status, name, ip, port, server_ip)
                VALUES (?,1,1,'真实国标','127.0.0.1',5060,'local'), (?,3,0,'真实 ONVIF','127.0.0.1',80,'local')
                """, realGb, realOnvif);
            data.update("""
                INSERT INTO tb_onvif_device (id, label, server_id, endpoint)
                VALUES ('existing','真实 ONVIF','local','http://127.0.0.1/onvif/device_service')
                """);
            location(data, realGb);
            location(data, realOnvif);

            initializer(data).seed();
            assertEquals(0, count(data, "SELECT COUNT(*) FROM tb_device_position WHERE device_id=?", deleted));
            assertEquals(1, count(data, "SELECT COUNT(*) FROM tb_device_position WHERE device_id=?", manual));
            assertEquals(7, count(data, "SELECT COUNT(*) FROM tb_device_position"));
            var controller = controller(data, "real=" + realGb);
            var byId = controller.overview(ADMIN).getData().devices()
                .stream().collect(Collectors.toUnmodifiableMap(DeviceMapController.Pin::deviceId, pin -> pin));
            for (String id : List.of(manual, realGb, realOnvif)) {
                var pin = byId.get(id);
                assertEquals("UNKNOWN", pin.coordinateSystem());
                assertArrayEquals(new double[]{121.5, 31.24}, pin.raw());
            }
            assertFalse(byId.get(realGb).startupExample());
            assertTrue(byId.get(realGb).regionPath().isEmpty());
            assertTrue(byId.get(manual).regionPath().isEmpty());
            assertEquals(List.of("310000", "310101"), byId.get(realOnvif).regionPath()
                .stream().map(TianyanRegionCatalog.RegionLabel::code).toList());
            assertFalse(byId.get(realOnvif).startupExample());
            assertTrue(byId.get(manual).startupExample());
            assertEquals("ONVIF", byId.get(realOnvif).protocol());
            var result = controller.at(ADMIN, "real", 1770000000000L).getData();
            assertNotNull(result);
            assertEquals(realGb, result.deviceId());
            assertEquals("UNKNOWN", result.coordinateSystem());

            String erased = StartupExampleIdentity.GB_DEVICE_IDS.get(2);
            data.update("DELETE FROM tb_device_position WHERE device_id=?", erased);
            initializer(data).seed();
            assertEquals(0, count(data, "SELECT COUNT(*) FROM tb_device_position WHERE device_id=?", erased));
            assertEquals(6, count(data, "SELECT COUNT(*) FROM tb_device_position"));
            String extend = data.queryForObject("SELECT extend FROM tb_device_position WHERE device_id=?", String.class, realGb);
            assertFalse(StartupOfflineDeviceExamples.seededLocation(extend));
        }
    }

    private static void location(JdbcTemplate jdbc, String id) {
        jdbc.update("""
            INSERT INTO tb_device_position (device_id, longitude, latitude, position_time, create_time)
            VALUES (?, '121.5', '31.24', '2026-01-14 00:00:00', '2026-01-14 00:00:00')
            """, id);
    }

    private static int count(JdbcTemplate jdbc, String sql, Object... args) {
        return jdbc.queryForObject(sql, Integer.class, args);
    }

    private static DeviceMapController controller(JdbcTemplate jdbc, String bindings) {
        var regions = new TianyanRegionCatalog(false, "", "", "", true);
        var service = mock(ImageCollectionRegionService.class);
        when(service.settings()).thenReturn(new ImageCollectionRegionService.Settings(regions.version(), 1, "DATABASE", List.of(
            new ImageCollectionRegionService.Binding("onvif-existing", "main", "310101"),
            new ImageCollectionRegionService.Binding("34020000001320001001", "a", "310101"),
            new ImageCollectionRegionService.Binding("34020000001320001001", "b", "310115"))));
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
        return new DeviceMapController(auth, new DevicePositionQueryManager(new DevicePositionQueryStore(jdbc)),
             new AmapBusinessSettings("", "", "", ""), service, regions, "UNKNOWN", bindings);
    }

    private static SingleConnectionDataSource database() {
        var source = new SingleConnectionDataSource("jdbc:sqlite::memory:", true);
        new ResourceDatabasePopulator(new ClassPathResource("db/voglander-sqlite.sql"),
            new ClassPathResource("db/migration/sqlite/1.0.12-onvif-devices.sql"),
            new ClassPathResource("db/migration/sqlite/1.0.21-business-runtime-settings.sql")).execute(source);
        return source;
    }

    @Test
    void degradedMapPreservesInventory() throws Exception {
        try (var source = database()) {
            var jdbc = new JdbcTemplate(source);
            initializer(jdbc).seed();
            var controller = controller(jdbc, "fixture=" + StartupExampleIdentity.GB_DEVICE_IDS.get(0));
            var settings = AmapBusinessSettingsTest.settings(dir, "A");
            settings.save("fixture_browser", "e".repeat(32));
            for (String material : List.of("A", "B")) {
                org.springframework.test.util.ReflectionTestUtils.setField(controller, "settings",
                    AmapBusinessSettingsTest.settings(dir, material));
                MockMvcBuilders.standaloneSetup(controller).build().perform(get(MAP).header("Authorization", ADMIN))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.webKey").value(material.equals("A") ? "fixture_browser" : ""))
                    .andExpect(jsonPath("$.data.bindings.fixture").value(StartupExampleIdentity.GB_DEVICE_IDS.get(0)))
                    .andExpect(jsonPath("$.data.coordinateSystem").value("UNKNOWN"))
                    .andExpect(jsonPath("$.data.devices.length()").value(6));
            }
        }
    }

    @Test
    void inventoryAndReceiveCutoffPreserveMapSemantics() throws Exception {
        try (var source = database()) {
            verifyInventory(new JdbcTemplate(source));
        }
    }

    public static void verifyInventory(JdbcTemplate data) throws Exception {
        String id = "34020000001320001001";
        var controller = controller(data, "real=" + id);
        var mvc = MockMvcBuilders.standaloneSetup(controller).build();
        String at = MAP + "/position-at";
        long cutoff = java.time.LocalDateTime.of(2025, 5, 2, 12, 0, 1)
            .atZone(java.time.ZoneId.systemDefault()).toInstant().toEpochMilli();
        mvc.perform(get(at).param("millis", "1").header("Authorization", ADMIN)).andExpect(status().isBadRequest());
        mvc.perform(get(at).param("source", "real").header("Authorization", ADMIN)).andExpect(status().isBadRequest());
        mvc.perform(get(at).param("source", "real").param("millis", "bad").header("Authorization", ADMIN))
            .andExpect(status().isBadRequest());
        assertNull(controller.at(ADMIN, "real", cutoff).getData());
        String insert = "INSERT INTO tb_device (device_id,type,status,ip,port,server_ip) VALUES (?,?,1,'local',80,'local')";
        data.update(insert, id, 1);
        data.update(insert, "abcdefghijklmnopqrst", 2);
        data.update(insert, "short", 1);
        data.update(insert, "onvif-existing", 3);
        data.update(insert, "onvif-orphan", 3);
        data.update(insert, "other-existing", 3);
        data.update(insert, "34020000001320001002", 4);
        data.update("INSERT INTO tb_onvif_device (id,label,server_id,endpoint) VALUES ('existing','test','local','local')");
        String position = "INSERT INTO tb_device_position (device_id,longitude,latitude,position_time,create_time) "
            + "VALUES (?,?,'31',?,?)";
        var time = java.time.LocalDateTime.of(2025, 5, 2, 12, 0, 1);
        for (String x : List.of("110", "111")) data.update(position, id, x, time.plusDays(1), time);
        data.update(position, id, "112", time.plusDays(2), time.plusDays(3));
        var devices = controller.overview(ADMIN).getData().devices();
        assertEquals(List.of(id, "abcdefghijklmnopqrst", "onvif-existing"),
            devices.stream().map(DeviceMapController.Pin::deviceId).toList());
        assertArrayEquals(new double[]{112, 31}, devices.get(0).raw());
        assertTrue(devices.get(0).regionPath().isEmpty());
        assertNull(devices.get(1).raw());
        assertEquals("existing", devices.get(2).onvifId());
        assertEquals("310101", devices.get(2).regionPath().get(1).code());
        assertArrayEquals(new double[]{111, 31}, controller.at(ADMIN, "real", cutoff).getData().raw());
        for (String source : List.of("", "missing", "' OR 1=1")) assertNull(controller.at(ADMIN, source, cutoff).getData());
        for (long millis : new long[]{-1, Long.MAX_VALUE, cutoff - 1000}) assertNull(controller.at(ADMIN, "real", millis).getData());
        mvc.perform(get(at).header("Authorization", ADMIN).param("source", "real").param("millis", Long.toString(cutoff)))
            .andExpect(status().isOk()).andExpect(jsonPath("$.data.raw[0]").value(111.0))
            .andExpect(jsonPath("$.data.regionPath").isEmpty());
        var batch = new java.util.ArrayList<Object[]>();
        for (int n = 500; n >= 0; n--) batch.add(new Object[]{String.format(java.util.Locale.ROOT, "%020d", n), 1});
        data.batchUpdate(insert, batch);
        var limited = controller.overview(ADMIN).getData().devices();
        assertEquals(500, limited.size());
        assertEquals("00000000000000000000", limited.get(0).deviceId());
        assertEquals("00000000000000000499", limited.get(499).deviceId());
        assertEquals(3, count(data, "SELECT COUNT(*) FROM tb_device_position WHERE device_id=?", id));
    }
}
