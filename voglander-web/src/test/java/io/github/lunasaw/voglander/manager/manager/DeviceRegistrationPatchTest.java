package io.github.lunasaw.voglander.manager.manager;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.util.ReflectionTestUtils.setField;

import java.nio.file.Path;
import java.util.List;

import org.apache.ibatis.mapping.Environment;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mybatis.spring.SqlSessionTemplate;
import org.mybatis.spring.transaction.SpringManagedTransactionFactory;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import org.springframework.cache.support.NoOpCacheManager;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;

import com.alibaba.fastjson2.JSON;
import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.MybatisSqlSessionFactoryBuilder;

import io.github.lunasaw.voglander.client.domain.event.ResolvedEventSource;
import io.github.lunasaw.voglander.manager.assembler.DeviceAssembler;
import io.github.lunasaw.voglander.manager.assembler.DeviceChannelAssembler;
import io.github.lunasaw.voglander.manager.domaon.dto.DeviceChannelDTO;
import io.github.lunasaw.voglander.manager.domaon.dto.DeviceDTO;
import io.github.lunasaw.voglander.manager.event.EventAssetIdentity;
import io.github.lunasaw.voglander.manager.event.EventPlatformProperties;
import io.github.lunasaw.voglander.manager.event.EventRegistrationIdentityManager;
import io.github.lunasaw.voglander.manager.service.impl.DeviceChannelServiceImpl;
import io.github.lunasaw.voglander.manager.service.impl.DeviceServiceImpl;
import io.github.lunasaw.voglander.repository.cache.redis.RedisCache;
import io.github.lunasaw.voglander.repository.cache.redis.RedisLockUtil;
import io.github.lunasaw.voglander.repository.config.SqliteSchemaInitializer;
import io.github.lunasaw.voglander.repository.device.DeviceRegistrationStore;
import io.github.lunasaw.voglander.repository.event.EventRegistrationIdentityStore;
import io.github.lunasaw.voglander.repository.mapper.DeviceChannelMapper;
import io.github.lunasaw.voglander.repository.mapper.DeviceMapper;
import io.github.lunasaw.voglander.web.api.channel.assembler.DeviceChannelWebAssembler;
import io.github.lunasaw.voglander.web.api.channel.req.DeviceChannelUpdateReq;
import io.github.lunasaw.voglander.web.api.device.DeviceController;
import io.github.lunasaw.voglander.web.api.device.assembler.DeviceWebAssembler;
import io.github.lunasaw.voglander.web.api.device.req.DeviceUpdateReq;

/** A second update must resolve the same identities from the committed asset, including its extension. */
class DeviceRegistrationPatchTest {
    private static final String SITE = "test-site";
    private static final String PROTOCOL = "GB28181";
    private final DeviceManager devices = new DeviceManager();
    private final DeviceChannelManager channels = new DeviceChannelManager();
    private final DeviceController controller = new DeviceController();
    private final EventPlatformProperties properties = new EventPlatformProperties(SITE);
    private JdbcTemplate db;
    private TransactionTemplate tx;
    private EventRegistrationIdentityManager registrations;
    private ResolvedEventSource original;

    @BeforeEach
    void setup(@TempDir Path directory) {
        var source = new DriverManagerDataSource("jdbc:sqlite:" + directory.resolve("patch.db"));
        var init = new SqliteSchemaInitializer();
        setField(init, "dataSource", source);
        init.initSchemaIfEmpty();
        db = new JdbcTemplate(source);
        var transactionManager = new DataSourceTransactionManager(source);
        tx = new TransactionTemplate(transactionManager);
        var config = new MybatisConfiguration(new Environment("patch", new SpringManagedTransactionFactory(), source));
        config.addMapper(DeviceMapper.class);
        config.addMapper(DeviceChannelMapper.class);
        var session = new SqlSessionTemplate(new MybatisSqlSessionFactoryBuilder().build(config));
        var deviceRows = new DeviceServiceImpl();
        var channelRows = new DeviceChannelServiceImpl();
        setField(deviceRows, "baseMapper", session.getMapper(DeviceMapper.class));
        setField(channelRows, "baseMapper", session.getMapper(DeviceChannelMapper.class));
        registrations = new EventRegistrationIdentityManager(new EventRegistrationIdentityStore(db), properties);
        var guard = new DeviceRegistrationManager(new DeviceRegistrationStore(db), deviceRows);
        setField(guard, "transactionManager", transactionManager);
        var beans = new DefaultListableBeanFactory();
        beans.registerSingleton("guard", guard);
        setField(devices, "registrations", beans.getBeanProvider(DeviceRegistrationManager.class));
        setField(devices, "deviceService", deviceRows);
        setField(devices, "deviceAssembler", new DeviceAssembler());
        setField(devices, "cacheManager", new NoOpCacheManager());
        setField(devices, "eventRegistrations", registrations);
        setField(controller, "deviceManager", devices);
        setField(controller, "registrations", guard);
        setField(controller, "deviceWebAssembler", new DeviceWebAssembler());
        var locks = mock(RedisLockUtil.class);
        when(locks.acquireForWrite(anyString(), eq(5))).thenReturn(mock(RedisLockUtil.WriteLock.class));
        setField(channels, "redisLockUtil", locks);
        setField(channels, "redisCache", mock(RedisCache.class));
        setField(channels, "cacheManager", new NoOpCacheManager());
        setField(channels, "deviceChannelService", channelRows);
        setField(channels, "deviceChannelAssembler", new DeviceChannelAssembler());
        setField(channels, "eventRegistrations", registrations);

        var device = new DeviceDTO.ExtendInfo();
        device.setSerialNumber("original");
        device.setExpires(300);
        db.update("""
            INSERT INTO tb_device (id, device_id, type, ip, port, server_ip, extend)
            VALUES (42, 'parent', 2, '192.0.2.1', 5060, '192.0.2.2', ?)
            """, JSON.toJSONString(device));
        var channel = new DeviceChannelDTO.ExtendInfo();
        channel.setChannelInfo("original");
        db.update("""
            INSERT INTO tb_device_channel (id, device_id, channel_id, extend) VALUES (43, 'parent', 'child', ?)
            """, JSON.toJSONString(channel));
        registrations.syncDeviceRegistration(PROTOCOL, "parent", fingerprint(), null);
        original = registrations.syncChannelRegistration(PROTOCOL, "parent", "child",
            EventAssetIdentity.channelFingerprint("parent", "child"));
    }

    private String fingerprint() {
        return db.queryForObject("SELECT type, ip, port, server_ip, extend FROM tb_device WHERE id = 42",
            (rs, i) -> EventAssetIdentity.deviceFingerprint(PROTOCOL, rs.getInt(1), rs.getString(2), rs.getInt(3),
                rs.getString(4), rs.getString(5)));
    }

    @ParameterizedTest
    @CsvSource({"single,true", "single,false", "batch,true", "batch,false", "query,true", "query,false"})
    void deviceNameOnlyPatchPreservesTheStoredFingerprintAndChild(String entry, boolean configured) {
        String initial = db.queryForObject("SELECT extend FROM tb_device WHERE id = 42", String.class);
        properties.setSiteId(configured ? SITE : null);
        for (String label : List.of("first", "second")) {
            var request = new DeviceUpdateReq();
            request.setId(42L);
            request.setName(label);
            switch (entry) {
                case "single" -> assertEquals(0, controller.update(request).get("code"));
                case "batch" -> assertEquals(0, controller.updateBatch(List.of(request)).get("code"));
                case "query" -> {
                    var key = new DeviceDTO();
                    key.setId(42L);
                    tx.executeWithoutResult(status ->
                        assertEquals(42L, devices.update(key, new DeviceWebAssembler().toDeviceDTO(request))));
                }
                default -> throw new AssertionError(entry);
            }
            assertEquals(label, db.queryForObject("SELECT name FROM tb_device WHERE id = 42", String.class));
            properties.setSiteId(SITE);
        }
        assertEquals(initial, db.queryForObject("SELECT extend FROM tb_device WHERE id = 42", String.class));
        assertStableRegistration();
    }

    @ParameterizedTest
    @CsvSource({"single,true", "single,false", "batch,true", "batch,false", "template,true", "template,false"})
    void channelNameOnlyPatchPreservesTheStoredExtensionAndRegistration(String entry, boolean configured) {
        String initial = db.queryForObject("SELECT extend FROM tb_device_channel WHERE id = 43", String.class);
        properties.setSiteId(configured ? SITE : null);
        for (String label : List.of("first", "second")) {
            var request = new DeviceChannelUpdateReq();
            request.setId(43L);
            request.setName(label);
            var dto = new DeviceChannelWebAssembler().toDeviceChannelDTO(request);
            tx.executeWithoutResult(status -> {
                switch (entry) {
                    case "single" -> assertEquals(43L, channels.updateDeviceChannel(dto));
                    case "batch" -> assertEquals(1, channels.batchUpdateDeviceChannel(List.of(dto)));
                    case "template" -> assertEquals(43L, channels.updateById(43L, dto));
                    default -> throw new AssertionError(entry);
                }
            });
            assertEquals(label, db.queryForObject("SELECT name FROM tb_device_channel WHERE id = 43", String.class));
            properties.setSiteId(SITE);
        }
        assertEquals(initial, db.queryForObject("SELECT extend FROM tb_device_channel WHERE id = 43", String.class));
        assertStableRegistration();
    }

    private void assertStableRegistration() {
        var parent = registrations.syncDeviceRegistration(PROTOCOL, "parent", fingerprint(), null);
        assertEquals(original.registrationId(), parent.registrationId());
        assertEquals(original, registrations.resolveCurrentEventSource(PROTOCOL, "parent", "child").orElseThrow());
        assertTrue(registrations.verifyActiveRegistration(original.registrationId(), original.channelRegistrationId(),
            original.authVersion()));
        assertEquals(1, db.queryForObject("SELECT COUNT(*) FROM tb_device_registration_identity", Integer.class));
        assertEquals(1, db.queryForObject("SELECT COUNT(*) FROM tb_channel_registration_identity", Integer.class));
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void explicitExtensionChangesStillWriteAndRetireTheReplacedDevice(boolean configured) {
        properties.setSiteId(configured ? SITE : null);
        var channel = new DeviceChannelUpdateReq();
        channel.setId(43L);
        var info = new DeviceChannelUpdateReq.ExtendInfoReq();
        info.setChannelInfo("updated");
        channel.setExtendInfo(info);
        tx.executeWithoutResult(status -> channels.updateDeviceChannel(new DeviceChannelWebAssembler().toDeviceChannelDTO(channel)));
        assertEquals("updated", JSON.parseObject(db.queryForObject("SELECT extend FROM tb_device_channel WHERE id = 43",
            String.class), DeviceChannelDTO.ExtendInfo.class).getChannelInfo());

        var request = new DeviceUpdateReq();
        request.setId(42L);
        var replacement = new DeviceUpdateReq.ExtendInfoReq();
        replacement.setSerialNumber("replacement");
        replacement.setExpires(300);
        request.setExtendInfo(replacement);
        assertEquals(0, controller.update(request).get("code"));
        assertEquals("replacement", JSON.parseObject(db.queryForObject("SELECT extend FROM tb_device WHERE id = 42",
            String.class), DeviceDTO.ExtendInfo.class).getSerialNumber());
        properties.setSiteId(SITE);
        assertTrue(registrations.resolveCurrentEventSource(PROTOCOL, "parent", "child").isEmpty());
        var parent = registrations.syncDeviceRegistration(PROTOCOL, "parent", fingerprint(), null);
        assertNotEquals(original.registrationId(), parent.registrationId());
    }
}
