package io.github.lunasaw.voglander.web.api.onvif;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import javax.sql.DataSource;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.extension.spring.MybatisSqlSessionFactoryBean;
import io.github.lunasaw.voglander.common.enums.DeviceAgreementEnum;
import io.github.lunasaw.voglander.manager.assembler.DeviceAssembler;
import io.github.lunasaw.voglander.manager.cache.DeviceCacheKey;
import io.github.lunasaw.voglander.manager.domaon.dto.DeviceDTO;
import io.github.lunasaw.voglander.manager.manager.DeviceManager;
import io.github.lunasaw.voglander.manager.service.impl.DeviceServiceImpl;
import io.github.lunasaw.voglander.repository.mapper.DeviceMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mybatis.spring.SqlSessionTemplate;
import org.sqlite.SQLiteDataSource;
import org.springframework.aop.support.AopUtils;
import org.springframework.cache.Cache;
import org.springframework.cache.CacheManager;
import org.springframework.cache.annotation.EnableCaching;
import org.springframework.cache.concurrent.ConcurrentMapCacheManager;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

class OnvifRegistryCacheTest {

    private static final String FIRST_ENDPOINT = "http://192.0.2.1:8080/onvif/device_service";
    private static final String EDITED_ENDPOINT = "https://192.0.2.2/onvif/device_service";
    private static final String OTHER_ENDPOINT = "http://192.0.2.3/onvif/device_service";

    @TempDir
    Path directory;

    private AnnotationConfigApplicationContext context;
    private JdbcTemplate db;
    private TransactionTemplate tx;
    private OnvifRegistry registry;
    private DeviceManager devices;
    private Cache cache;

    @BeforeEach
    void setUp() throws Exception {
        var source = new SQLiteDataSource();
        source.setUrl("jdbc:sqlite:" + directory.resolve("onvif-cache.db"));
        db = new JdbcTemplate(source);
        new ResourceDatabasePopulator(new ClassPathResource("db/voglander-sqlite.sql"),
            new ClassPathResource("db/migration/sqlite/1.0.12-onvif-devices.sql"),
            new ClassPathResource("db/migration/sqlite/1.0.13-onvif-credential-rules.sql")).execute(source);

        var configuration = new MybatisConfiguration();
        configuration.setMapUnderscoreToCamelCase(true);
        configuration.addMapper(DeviceMapper.class);
        var mapperFactory = new MybatisSqlSessionFactoryBean();
        mapperFactory.setDataSource(source);
        mapperFactory.setConfiguration(configuration);
        var sessions = new SqlSessionTemplate(mapperFactory.getObject());

        context = new AnnotationConfigApplicationContext();
        context.registerBean(DataSource.class, () -> source);
        context.registerBean(DeviceMapper.class, () -> sessions.getMapper(DeviceMapper.class));
        context.registerBean(DeviceAssembler.class);
        context.registerBean(DeviceServiceImpl.class);
        context.register(CacheConfiguration.class);
        context.refresh();
        devices = context.getBean(DeviceManager.class);
        cache = context.getBean(CacheManager.class).getCache(DeviceCacheKey.CACHE_NAME);

        var transactionManager = new DataSourceTransactionManager(source);
        tx = new TransactionTemplate(transactionManager);
        var manager = OnvifRegistryTestFixture.transactionalManager(db, devices, transactionManager);
        registry = new OnvifRegistry(manager);
        assertTrue(AopUtils.isAopProxy(manager));
        assertTrue(AopUtils.isAopProxy(devices));
    }

    @AfterEach
    void closeContext() {
        if (context != null) {
            context.close();
        }
    }

    @Test
    void newRegistrationCreatesLinkedAssetAndKeepsUnrelatedCache() {
        WarmAsset other = warm(registry.save(null, "Other", "node-b", OTHER_ENDPOINT));

        var camera = registry.save(null, " First ", "node-a", FIRST_ENDPOINT);
        String key = "onvif-" + camera.id();
        Map<String, Object> row = assetRow(key);
        Long id = ((Number) row.get("id")).longValue();
        assertEquals(camera, registry.get(camera.id()));
        assertEquals("First", row.get("name"));
        assertEquals("node-a", row.get("server_ip"));
        assertEquals("192.0.2.1", row.get("ip"));
        assertEquals(8080, row.get("port"));
        assertEquals(DeviceAgreementEnum.ONVIF_IPC.getType(), row.get("type"));
        assertEquals(0, row.get("status"));
        assertNull(cache.get(DeviceCacheKey.byId(id)));
        assertNull(cache.get(DeviceCacheKey.byDeviceId(key)));
        assertEquals("First", devices.getDeviceDTOById(id).getName());
        assertNull(cache.get(DeviceCacheKey.byId(id)), "the actual primary-key read does not use the cache");
        assertEquals("First", devices.getDtoByDeviceId(key).getName());
        assertNotNull(cache.get(DeviceCacheKey.byDeviceId(key)));
        assertWarm(other);
    }

    @Test
    void committedEditInvalidatesBothTargetKeysAfterCommit() {
        var camera = registry.save(null, "First", "node-a", FIRST_ENDPOINT);
        WarmAsset target = warm(camera);
        WarmAsset other = warm(registry.save(null, "Other", "node-b", OTHER_ENDPOINT));

        tx.executeWithoutResult(status -> {
            var changed = registry.save(camera.id(), " Second ", "node-b", EDITED_ENDPOINT);
            assertEquals(changed, registry.get(camera.id()));
            assertEquals("Second", assetRow(target.deviceId()).get("name"));
            assertWarm(target);
            assertWarm(other);
        });

        assertEquals(443, assetRow(target.deviceId()).get("port"));
        assertEquals("Second", devices.getDeviceDTOById(target.id()).getName());
        assertEquals("Second", devices.getByDeviceId(target.deviceId()).getName());
        assertInvalidated(target);
        assertEquals("Second", devices.getDtoByDeviceId(target.deviceId()).getName());
        assertWarm(other);
    }

    @Test
    void committedDeleteInvalidatesBothKeysAndPreservesUnrelatedRows() {
        var camera = registry.save(null, "First", "node-a", FIRST_ENDPOINT);
        WarmAsset target = warm(camera);
        var otherCamera = registry.save(null, "Other", "node-b", OTHER_ENDPOINT);
        WarmAsset other = warm(otherCamera);
        seedTrust(camera.id(), FIRST_ENDPOINT);
        seedTrust(otherCamera.id(), OTHER_ENDPOINT);
        seedTrust("orphan", OTHER_ENDPOINT);

        tx.executeWithoutResult(status -> {
            registry.delete(camera.id());
            assertEquals(0, assetCount(target.deviceId()));
            assertWarm(target);
        });

        assertRejection(404, "ONVIF 设备不存在", () -> registry.delete(camera.id()));
        assertEquals(0, assetCount(target.deviceId()));
        assertEquals(List.of(otherCamera.id(), "orphan"),
            db.queryForList("SELECT camera_id FROM tb_onvif_credential_trust ORDER BY camera_id", String.class));
        assertNull(devices.getDeviceDTOById(target.id()));
        assertNull(devices.getByDeviceId(target.deviceId()));
        assertInvalidated(target);
        assertNull(devices.getDtoByDeviceId(target.deviceId()));
        assertEquals(otherCamera, registry.get(otherCamera.id()));
        assertWarm(other);
    }

    @Test
    void deleteOrphanClearsTheOldAssetOnlyAfterCommit() {
        var camera = registry.save(null, "First", "node-a", FIRST_ENDPOINT);
        WarmAsset target = warm(camera);
        db.update("DELETE FROM tb_device WHERE device_id = ?", target.deviceId());

        tx.executeWithoutResult(status -> {
            registry.delete(camera.id());
            assertWarm(target);
            status.setRollbackOnly();
        });
        assertEquals(camera, registry.get(camera.id()));
        assertWarm(target);

        tx.executeWithoutResult(status -> {
            registry.delete(camera.id());
            assertWarm(target);
        });
        assertInvalidated(target);
        assertNull(devices.getDtoByDeviceId(target.deviceId()));
    }

    @Test
    void deletingRegistrationPreservesARealAssetOfAnotherTypeWithTheSameId() {
        var camera = registry.save(null, "Other protocol", "node-a", FIRST_ENDPOINT);
        db.update("UPDATE tb_device SET type = 1 WHERE device_id = ?", "onvif-" + camera.id());
        WarmAsset unrelated = warm(camera);
        registry.delete(camera.id());
        assertEquals(1, assetCount(unrelated.deviceId()));
        assertWarm(unrelated);
    }

    @Test
    void rolledBackEditAndDeletePreserveRowsAndBothWarmKeys() {
        var camera = registry.save(null, "First", "node-a", FIRST_ENDPOINT);
        WarmAsset target = warm(camera);
        Map<String, Object> before = assetRow(target.deviceId());
        seedTrust(camera.id(), FIRST_ENDPOINT);

        tx.executeWithoutResult(status -> {
            registry.save(camera.id(), "Second", "node-b", EDITED_ENDPOINT);
            assertEquals("Second", assetRow(target.deviceId()).get("name"));
            assertWarm(target);
            status.setRollbackOnly();
        });
        assertEquals(camera, registry.get(camera.id()));
        assertEquals(before, assetRow(target.deviceId()));
        assertWarm(target);

        tx.executeWithoutResult(status -> {
            registry.delete(camera.id());
            assertEquals(0, assetCount(target.deviceId()));
            assertWarm(target);
            status.setRollbackOnly();
        });
        assertEquals(camera, registry.get(camera.id()));
        assertEquals(before, assetRow(target.deviceId()));
        assertEquals(List.of(camera.id()), db.queryForList("SELECT camera_id FROM tb_onvif_credential_trust", String.class));
        assertWarm(target);
    }

    @Test
    void duplicateMissingCameraAndMissingAssetPreserveEstablishedRejections() {
        var camera = registry.save(null, "First", "node-a", FIRST_ENDPOINT);
        WarmAsset target = warm(camera);
        Map<String, Object> beforeAsset = assetRow(target.deviceId());
        assertRejection(409, "该媒体节点已添加此设备", () -> registry.save(null, "Duplicate", "node-a", FIRST_ENDPOINT));
        assertEquals(1, db.queryForObject("SELECT count(*) FROM tb_onvif_device", Integer.class));
        assertEquals(1, db.queryForObject("SELECT count(*) FROM tb_device", Integer.class));
        assertEquals(beforeAsset, assetRow(target.deviceId()));
        assertWarm(target);
        assertRejection(404, "ONVIF 设备不存在",
            () -> registry.save("missing", "Second", "node-b", EDITED_ENDPOINT));

        db.update("DELETE FROM tb_device WHERE device_id = ?", target.deviceId());
        assertRejection(409, "设备资产关联不存在，请检查数据",
            () -> registry.save(camera.id(), "Second", "node-b", EDITED_ENDPOINT));
        assertEquals(camera, registry.get(camera.id()));
        assertEquals(0, assetCount(target.deviceId()));
        assertWarm(target);
    }

    private void seedTrust(String cameraId, String address) {
        db.update("INSERT INTO tb_onvif_credential_trust VALUES (?, ?, ?, ?, ?)",
            cameraId, "node-a", address, "fixture", "synthetic-serial");
    }

    private int assetCount(String deviceId) {
        return db.queryForObject("SELECT count(*) FROM tb_device WHERE device_id = ?", Integer.class, deviceId);
    }

    private Map<String, Object> assetRow(String deviceId) {
        return db.queryForMap("SELECT * FROM tb_device WHERE device_id = ?", deviceId);
    }

    private WarmAsset warm(OnvifRegistry.Camera camera) {
        String deviceId = "onvif-" + camera.id();
        DeviceDTO business = devices.getDtoByDeviceId(deviceId);
        assertNotNull(business);
        assertSame(business, cache.get(DeviceCacheKey.byDeviceId(deviceId), DeviceDTO.class));
        assertNull(cache.get(DeviceCacheKey.byId(business.getId())));
        DeviceDTO primary = devices.getDeviceDTOById(business.getId());
        cache.put(DeviceCacheKey.byId(primary.getId()), primary);
        return new WarmAsset(primary.getId(), deviceId, primary, business);
    }

    private void assertWarm(WarmAsset asset) {
        assertSame(asset.primary(), cache.get(DeviceCacheKey.byId(asset.id()), DeviceDTO.class));
        assertSame(asset.business(), devices.getDtoByDeviceId(asset.deviceId()));
    }

    private void assertInvalidated(WarmAsset asset) {
        assertAll(
            () -> assertNull(cache.get(DeviceCacheKey.byDeviceId(asset.deviceId())), "cached business read key"),
            () -> assertNull(cache.get(DeviceCacheKey.byId(asset.id())), "manually primed primary-key cache entry"));
    }

    private static void assertRejection(int status, String reason, Runnable action) {
        ResponseStatusException failure = assertThrows(ResponseStatusException.class, action::run);
        assertEquals(status, failure.getStatusCode().value());
        assertEquals(reason, failure.getReason());
    }

    private record WarmAsset(Long id, String deviceId, DeviceDTO primary, DeviceDTO business) {}

    // 仅通过本测试的 context.register 加载，避免应用扫描到固定的 device 缓存列表。
    @EnableCaching(proxyTargetClass = true)
    static class CacheConfiguration {
        @Bean
        CacheManager cacheManager() {
            return new ConcurrentMapCacheManager(DeviceCacheKey.CACHE_NAME);
        }

        @Bean
        DeviceManager deviceManager() {
            return new DeviceManager();
        }
    }
}
