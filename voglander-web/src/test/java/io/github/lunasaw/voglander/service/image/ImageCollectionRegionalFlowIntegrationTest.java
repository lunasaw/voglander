package io.github.lunasaw.voglander.service.image;

import static org.junit.jupiter.api.Assertions.*;

import java.sql.SQLException;
import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;

import javax.sql.DataSource;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.datasource.DataSourceUtils;

import io.github.lunasaw.voglander.BaseTest;
import io.github.lunasaw.voglander.common.exception.ServiceException;
import io.github.lunasaw.voglander.manager.domaon.dto.task.BizTaskAccessScopeDTO;
import io.github.lunasaw.voglander.manager.manager.ImageCollectionRegionBindingManager;
import io.github.lunasaw.voglander.manager.service.DeviceChannelService;
import io.github.lunasaw.voglander.manager.service.DeviceService;
import io.github.lunasaw.voglander.repository.entity.DeviceChannelDO;
import io.github.lunasaw.voglander.repository.entity.DeviceDO;
import io.github.lunasaw.voglander.service.image.ImageCollectionRegionService.Binding;
import io.github.lunasaw.voglander.service.image.ImageCollectionRegionService.Replacement;

/** Synthetic test profile only; inserted records and settings changes are rolled back. */
class ImageCollectionRegionalFlowIntegrationTest extends BaseTest {
    @Autowired private ImageCollectionRegionService regions;
    @Autowired private ImageCollectionApplicationService collection;
    @Autowired private DeviceService devices;
    @Autowired private DeviceChannelService channels;
    @Autowired private DataSource dataSource;
    @Autowired private io.github.lunasaw.voglander.manager.manager.DeviceManager deviceManager;
    @Autowired private io.github.lunasaw.voglander.manager.manager.DeviceChannelManager channelManager;
    @Autowired private ImageCollectionRegionBindingManager bindings;
    @org.junit.jupiter.api.io.TempDir java.nio.file.Path fixtureDir;

    @Test
    void explicitBindingMakesChannelSelectableAndRemovalDoesNotRewriteTaskHistory() throws Exception {
        assertDatabaseEngine();
        var current = new io.github.lunasaw.voglander.service.tianyan.TianyanRegionCatalog(false, "", "", "", true);
        var active = new ImageCollectionRegionService(current, deviceManager, channelManager, bindings, "", "");
        collection.setRegions(active);
        try {
            verifyRevisionFlow(active);
        } finally {
            collection.setRegions(regions);
        }
    }

    private void verifyRevisionFlow(ImageCollectionRegionService active) throws Exception {
        String deviceId = "test-region-" + UUID.randomUUID();
        String channelId = "test-channel";
        var now = LocalDateTime.now().withNano(0);
        seedCamera(deviceId, channelId, now);
        String version = active.directory(null, null).regionVersion();
        assertTrue(active.directory("440000", version).items().stream().anyMatch(city -> "440100".equals(city.code())));
        long before = active.settings().revision();
        assertFalse(active.candidates("440100", version).items().stream().anyMatch(item -> deviceId.equals(item.deviceId())));
        var binding = new Binding(deviceId, channelId, "440106");
        assertThrows(ServiceException.class,
            () -> active.replace(new Replacement(version, before, List.of(binding, binding), active.settings().catalogIdentity())));
        assertThrows(ServiceException.class,
            () -> active.replace(new Replacement(version, before, List.of(new Binding(deviceId, "wrong-channel", "440100")), active.settings().catalogIdentity())));
        var saved = active.replace(new Replacement(version, before, List.of(binding), active.settings().catalogIdentity()));
        assertEquals(before + 1, saved.revision());
        assertEquals(saved, active.settings());
        assertEquals(channelId, active.candidates("440000", version).items().get(0).channelId());
        assertTrue(active.candidates("440600", version).items().isEmpty());

        var start = now.plusHours(1);
        String ownerId = "test-owner-" + UUID.randomUUID();
        var request = new ImageCollectionCreateCommand("Test regional collection", "SCHEDULED", deviceId,
            channelId, start, start.plusMinutes(5), 300L, "PERMANENT", "USER", ownerId, null,
            UUID.randomUUID().toString(), "440000", version);
        var task = collection.create(request);
        var conflict = assertThrows(ServiceException.class, () -> active.replace(new Replacement(version, before, List.of())));
        assertEquals(409, conflict.getCode());
        active.replace(new Replacement(version, saved.revision(), List.of()));
        assertTrue(active.candidates("440000", version).items().isEmpty());
        assertEquals("DATABASE", active.settings().source());
        assertEquals(task.getTaskId(), collection.create(request).getTaskId());

        var scope = BizTaskAccessScopeDTO.owner("USER", ownerId);
        var cityHistory = collection.getEnrichedPage(null, null, null, null, null, scope, 1, 20, "440100", version);
        assertEquals(1, cityHistory.getTotal());
        assertEquals(task.getTaskId(), cityHistory.getRecords().get(0).getTask().getTaskId());
        assertEquals("440106", cityHistory.getRecords().get(0).getConfig().getCaptureOptions().getString("regionCode"));
        assertEquals(0, collection.getEnrichedPage(null, null, null, null, null, scope, 1, 20, "440600", version).getTotal());
        assertEquals(0, collection.getEnrichedPage(null, null, null, null, null,
            BizTaskAccessScopeDTO.owner("USER", "other"), 1, 20, "440000", version).getTotal());
        var snapshot = new io.github.lunasaw.voglander.web.api.image.assembler.ImageCollectionWebAssembler()
            .toVO(cityHistory.getRecords().get(0));
        assertEquals("天河区", snapshot.getRegionLabel());
        assertEquals(List.of("440000", "440100", "440106"), snapshot.getRegionPath().stream()
            .map(io.github.lunasaw.voglander.web.api.image.vo.ImageCollectionVO.RegionLabel::code).toList());
        var next = java.nio.file.Files.writeString(fixtureDir.resolve("next.json"), """
            {"version":"test-next-v2","asOf":"2025-01-01","publicationUri":"https://example.invalid/regions",
              "reuseReference":"https://example.invalid/reuse","regions":[
                {"code":"440000","parentCode":null,"level":"PROVINCE","label":"新版省名"},
                {"code":"440100","parentCode":"440000","level":"CITY","label":"新版市名"},
                {"code":"440300","parentCode":"440000","level":"CITY","label":"深圳市"},
                {"code":"440106","parentCode":"440300","level":"DISTRICT","label":"新版区名"},
                {"code":"440600","parentCode":"440000","level":"CITY","label":"佛山市"}
              ]}
            """);
        var nextCatalog = new io.github.lunasaw.voglander.service.tianyan.TianyanRegionCatalog(
            true, next.toString(), "test-next-v2", "");
        collection.setRegions(new ImageCollectionRegionService(nextCatalog, deviceManager, channelManager, bindings, "", ""));
        try {
            var oldHistory = collection.getEnrichedPage(null, null, null, null, null, scope, 1, 20, "440100", version);
            assertEquals(1, oldHistory.getTotal());
            assertEquals("天河区", oldHistory.getRecords().get(0).getConfig().getCaptureOptions().getString("regionLabel"));
            assertEquals(0, collection.getEnrichedPage(null, null, null, null, null, scope, 1, 20,
                "440000", "test-next-v2").getTotal());
            assertEquals(0, collection.getEnrichedPage(null, null, null, null, null, scope, 1, 20, "440300", version).getTotal());
            assertEquals(1, collection.getEnrichedPage(null, null, null, null, null, scope, 1, 20, "440106", version).getTotal());
            assertEquals(task.getTaskId(), collection.create(request).getTaskId());
        } finally {
            collection.setRegions(active);
        }
    }

    @Test
    void bindingsRequireCurrentCatalogIdentity() throws Exception {
        assertDatabaseEngine();
        String code = "990101", version = "annual-2025";
        String device = "probe-" + UUID.randomUUID(), channel = "one";
        var now = LocalDateTime.now().withNano(0);
        seedCamera(device, channel, now);
        var a = probeCatalog("alpha", version);
        collection.setRegions(a);
        try {
            var saved = a.replace(new Replacement(version, a.settings().revision(), List.of(new Binding(device, channel, code)), a.settings().catalogIdentity()));
            assertEquals(1, probeCatalog("alpha", version).candidates(code, version).items().size());
            var start = now.plusHours(1);
            var request = new ImageCollectionCreateCommand("probe", "SCHEDULED", device, channel, start,
                start.plusMinutes(5), 300L, "PERMANENT", "USER", device, null, UUID.randomUUID().toString(), code, version);
            var task = collection.create(request);
            for (String next : List.of("beta-2025", version)) {
                var b = probeCatalog("beta", next);
                collection.setRegions(b);
                boolean collision = version.equals(next);
                assertEquals(saved.revision(), b.settings().revision());
                assertTrue(b.candidates(code, next).items().isEmpty());
                assertTrue(b.settings().bindings().isEmpty());
                if (collision) {
                    var assignment = List.of(new Binding(device, channel, code));
                    assertThrows(ServiceException.class, () -> b.replace(new Replacement(next, saved.revision(), assignment, saved.catalogIdentity())));
                    assertThrows(ServiceException.class, () -> b.replace(new Replacement(next, saved.revision(), assignment)));
                    var rebound = b.replace(new Replacement(next, saved.revision(), assignment, b.settings().catalogIdentity()));
                    assertEquals(1, b.candidates(code, next).items().size());
                    b.replace(new Replacement(next, rebound.revision(), List.of()));
                    assertTrue(b.candidates(code, next).items().isEmpty());
                }
                if (collision) assertEquals("beta-zone", b.directory("990000", next).items().get(0).label());
                var history = collection.getEnrichedPage(null, null, null, null, null,
                    BizTaskAccessScopeDTO.owner("USER", device), 1, 20, code, version);
                assertEquals(1, history.getTotal());
                var row = history.getRecords().get(0);
                assertEquals(task.getTaskId(), row.getTask().getTaskId());
                var view = new io.github.lunasaw.voglander.web.api.image.assembler.ImageCollectionWebAssembler().toVO(row);
                assertEquals("alpha-zone", view.getRegionLabel());
                assertEquals(3, view.getRegionPath().size());
            }
        } finally { collection.setRegions(regions); }
    }

    private ImageCollectionRegionService probeCatalog(String source, String version) throws Exception {
        boolean a = source.equals("alpha");
        var json = """
            {"version":"%s","asOf":"2025-01-01","publicationUri":"https://%s.invalid/source","reuseReference":"https://%s.invalid/demo",
            "regions":[{"code":"440000","parentCode":null,"level":"PROVINCE","label":"fixture-root"},
            {"code":"440100","parentCode":"440000","level":"CITY","label":"fixture-one"},
            {"code":"440300","parentCode":"440000","level":"CITY","label":"fixture-two"},
            {"code":"440600","parentCode":"440000","level":"CITY","label":"fixture-three"},
            {"code":"990000","parentCode":null,"level":"PROVINCE","label":"%s-root","municipality":%s},
            %s{"code":"990101","parentCode":"%s","level":"DISTRICT","label":"%s-zone"}]}
            """.formatted(version,source,source,source,!a,
                a ? "{\"code\":\"990100\",\"parentCode\":\"990000\",\"level\":\"CITY\",\"label\":\"alpha-city\"}," : "",
                a ? "990100" : "990000", source);
        var file = java.nio.file.Files.writeString(fixtureDir.resolve(source+".json"),json);
        String digest = java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(java.nio.file.Files.readAllBytes(file)));
        var catalog = new io.github.lunasaw.voglander.service.tianyan.TianyanRegionCatalog(true, file.toString(),version,digest,true,
            "https://"+source+".invalid/source","https://"+source+".invalid/demo",true);
        return new ImageCollectionRegionService(catalog, deviceManager, channelManager, bindings, "", "");
    }

    private void assertDatabaseEngine() throws SQLException {
        var connection = DataSourceUtils.getConnection(dataSource);
        try {
            String actual = connection.getMetaData().getDatabaseProductName();
            assertEquals(System.getProperty("voglander.test.expected-database", "SQLite"), actual,
                "Verify the actual JDBC engine used by this transaction");
            System.out.println("Verified region-flow JDBC engine: " + actual);
        } finally {
            DataSourceUtils.releaseConnection(connection, dataSource);
        }
    }

    private void seedCamera(String deviceId, String channelId, LocalDateTime now) {
        var device = new DeviceDO();
        device.setCreateTime(now);
        device.setUpdateTime(now);
        device.setDeviceId(deviceId);
        device.setType(1);
        device.setStatus(1);
        device.setName("Synthetic camera");
        device.setIp("127.0.0.1");
        device.setPort(5060);
        device.setRegisterTime(now);
        device.setKeepaliveTime(now);
        device.setServerIp("127.0.0.1");
        assertTrue(devices.save(device));

        var channel = new DeviceChannelDO();
        channel.setCreateTime(now);
        channel.setUpdateTime(now);
        channel.setStatus(1);
        channel.setChannelId(channelId);
        channel.setDeviceId(deviceId);
        channel.setName("Synthetic channel");
        channel.setMissingCount(0);
        assertTrue(channels.save(channel));
    }
}
