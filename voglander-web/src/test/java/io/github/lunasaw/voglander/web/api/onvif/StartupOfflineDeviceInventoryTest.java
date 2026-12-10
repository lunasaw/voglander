package io.github.lunasaw.voglander.web.api.onvif;

import io.github.lunasaw.voglander.common.constant.device.StartupExampleIdentity;
import io.github.lunasaw.voglander.manager.domaon.dto.DeviceDTO;
import io.github.lunasaw.voglander.manager.domaon.dto.cascade.CascadePlatformDTO;
import io.github.lunasaw.voglander.web.api.cascade.vo.CascadePlatformVO;
import io.github.lunasaw.voglander.web.api.device.vo.DeviceVO;
import io.github.lunasaw.voglander.web.config.StartupOfflineDeviceInitializer;
import java.time.LocalDateTime;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.server.ResponseStatusException;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class StartupOfflineDeviceInventoryTest {
    @Test
    void emptyDatabaseSeedsRealOfflineRecordsOnceAndOnvifDetailsUseRegistry() throws Exception {
        try (var source = database()) {
            var jdbc = new JdbcTemplate(source);
            var initializer = new StartupOfflineDeviceInitializer(jdbc);
            initializer.seed();
            initializer.seed();
            assertEquals(3, rows(jdbc, "SELECT COUNT(*) FROM tb_device WHERE type=1 AND status=0"));
            assertEquals(3, rows(jdbc, "SELECT COUNT(*) FROM tb_device WHERE type=3 AND status=0"));
            assertEquals(0, rows(jdbc, "SELECT COUNT(*) FROM tb_device WHERE status=1"));
            assertEquals(3, rows(jdbc, """
                SELECT COUNT(*) FROM tb_device_channel c JOIN tb_device d ON c.device_id=d.device_id
                WHERE c.status=0 AND d.type=1
                """));
            assertEquals(1, rows(jdbc, """
                SELECT COUNT(*) FROM tb_cascade_platform
                WHERE platform_id=? AND enabled=0 AND register_status=0 AND password=''
                """, StartupExampleIdentity.UPSTREAM_PLATFORM_ID));
            assertEquals(0, rows(jdbc, "SELECT COUNT(*) FROM tb_cascade_channel"));

            String gbId = StartupExampleIdentity.GB_DEVICE_IDS.get(0);
            var vo = jdbc.queryForObject("""
                SELECT id, device_id, name, type, status, register_time, keepalive_time, extend
                FROM tb_device WHERE device_id=?
                """, (rs, n) -> {
                    var dto = new DeviceDTO();
                    dto.setId(rs.getLong("id"));
                    dto.setDeviceId(rs.getString("device_id"));
                    dto.setName(rs.getString("name"));
                    dto.setType(rs.getInt("type"));
                    dto.setStatus(rs.getInt("status"));
                    dto.setRegisterTime(rs.getObject("register_time", LocalDateTime.class));
                    dto.setKeepaliveTime(rs.getObject("keepalive_time", LocalDateTime.class));
                    dto.setExtend(rs.getString("extend"));
                    return DeviceVO.convertVO(dto);
                }, gbId);
            assertNotNull(vo);
            assertEquals("离线", vo.getStatusName());
            assertEquals(Boolean.TRUE, vo.getStartupExample());
            assertEquals(List.of("REGISTER", "CATALOG", "HEARTBEAT", "OFFLINE"),
                vo.getStartupHistory().stream().map(event -> event.kind()).toList());
            assertTrue(vo.getKeepaliveTime() >= vo.getRegisterTime());

            var platform = new CascadePlatformDTO();
            platform.setPlatformId(StartupExampleIdentity.UPSTREAM_PLATFORM_ID);
            platform.setEnabled(0);
            platform.setRegisterStatus(0);
            var platformVo = CascadePlatformVO.convertVO(platform);
            assertEquals(Boolean.TRUE, platformVo.getStartupExample());
            assertEquals("启动示例 · 上级平台", platformVo.getName());

            var registry = new OnvifRegistry(jdbc);
            assertTrue(registry.list().stream().allMatch(OnvifRegistry.Camera::offlineExample));
            var id = registry.list().get(0).id();
            assertEquals(3, registry.list().size());
            assertEquals("offline", registry.get(id).status());
            assertThrows(ResponseStatusException.class,
                () -> new OnvifNetwork("0.0.0.0/8,127.0.0.0/8").device(registry.get(id).address()));
            var presence = new OnvifPresence(registry, null, null, null, true);
            assertEquals("offline", presence.probe(id, null).getData().state());
            var controller = new OnvifController(null, registry, null, null, null, null);
            var mvc = MockMvcBuilders.standaloneSetup(controller).build();
            mvc.perform(get("/api/v1/onvif/devices"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()").value(3))
                .andExpect(jsonPath("$.data[0].startupExample").value(true))
                .andExpect(jsonPath("$.data[0].status").value("offline"));
            mvc.perform(get("/api/v1/onvif/devices/" + id))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.startupHistory[0].kind").value("DISCOVERY"))
                .andExpect(jsonPath("$.data.startupHistory[2].kind").value("OFFLINE"));

            // Ordinary ONVIF delete and direct normal-table GB deletion both survive restart.
            registry.delete(id);
            jdbc.update("DELETE FROM tb_device WHERE device_id=?", gbId);
            jdbc.update("DELETE FROM tb_cascade_platform WHERE platform_id=?", StartupExampleIdentity.UPSTREAM_PLATFORM_ID);
            new StartupOfflineDeviceInitializer(jdbc).seed();
            assertEquals(2, rows(jdbc, "SELECT COUNT(*) FROM tb_device WHERE type=1"));
            assertEquals(2, registry.list().size());
            assertEquals(0, rows(jdbc, "SELECT COUNT(*) FROM tb_cascade_platform"));
        }
    }

    @Test
    void upgradeStaysNonintrusiveForExistingInventoriesAndRecordsTheDecision() {
        try (var source = database()) {
            var jdbc = new JdbcTemplate(source);
            jdbc.update("""
                INSERT INTO tb_device (device_id, type, status, name, ip, port, server_ip)
                VALUES ('34020000001320001001',2,1,'已有国标 NVR','127.0.0.1',5060,'local')
                """);
            jdbc.update("""
                INSERT INTO tb_device (device_id, type, status, name, ip, port, server_ip)
                VALUES ('onvif-existing',3,0,'已有 ONVIF','127.0.0.1',80,'local')
                """);
            jdbc.update("""
                INSERT INTO tb_onvif_device(id, label, server_id, endpoint)
                VALUES ('existing','已有 ONVIF','local','http://127.0.0.1/onvif/device_service')
                """);
            jdbc.update("""
                INSERT INTO tb_cascade_platform
                    (platform_id,platform_ip,platform_port,platform_domain,local_client_id,enabled)
                VALUES ('34020000002000001001','127.0.0.1',5060,'34020000','34020000001320001001',0)
                """);
            new StartupOfflineDeviceInitializer(jdbc).seed();
            assertEquals(2, rows(jdbc, "SELECT COUNT(*) FROM tb_device"));
            assertEquals(1, rows(jdbc, "SELECT COUNT(*) FROM tb_device WHERE status=1"));
            assertEquals(1, rows(jdbc, "SELECT COUNT(*) FROM tb_cascade_platform"));
            assertEquals(1, rows(jdbc, "SELECT COUNT(*) FROM tb_cascade_platform WHERE platform_id='34020000002000001001'"));
            var realOnvif = new OnvifRegistry(jdbc).get("existing");
            assertNull(realOnvif.startupExample());
            assertNull(realOnvif.status());
            jdbc.update("DELETE FROM tb_device");
            jdbc.update("DELETE FROM tb_onvif_device");
            jdbc.update("DELETE FROM tb_cascade_platform");
            new StartupOfflineDeviceInitializer(jdbc).seed();
            assertEquals(0, rows(jdbc, "SELECT COUNT(*) FROM tb_device"));
            assertEquals(0, rows(jdbc, "SELECT COUNT(*) FROM tb_onvif_device"));
            assertEquals(0, rows(jdbc, "SELECT COUNT(*) FROM tb_cascade_platform"));
        }
    }

    private static int rows(JdbcTemplate jdbc, String sql, Object... args) {
        return jdbc.queryForObject(sql, Integer.class, args);
    }

    private static SingleConnectionDataSource database() {
        var source = new SingleConnectionDataSource("jdbc:sqlite::memory:", true);
        new ResourceDatabasePopulator(new ClassPathResource("db/voglander-sqlite.sql"),
            new ClassPathResource("db/migration/sqlite/1.0.12-onvif-devices.sql"),
            new ClassPathResource("db/migration/sqlite/1.0.21-business-runtime-settings.sql")).execute(source);
        return source;
    }
}
