package io.github.lunasaw.voglander.manager.event;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.annotation.Transactional;

import io.github.lunasaw.voglander.BaseTest;
import io.github.lunasaw.voglander.client.domain.event.RegistrationStatus;
import io.github.lunasaw.voglander.client.domain.event.ResolvedEventSource;
import io.github.lunasaw.voglander.manager.domaon.dto.DeviceChannelDTO;
import io.github.lunasaw.voglander.manager.domaon.dto.DeviceDTO;
import io.github.lunasaw.voglander.manager.manager.DeviceChannelManager;
import io.github.lunasaw.voglander.manager.manager.DeviceManager;
import io.github.lunasaw.voglander.support.UniqueKeyFactory;

@DisplayName("PR-1 — DeviceManager & DeviceChannelManager 换代身份钩子集成测试")
@Transactional
class EventDeviceLifecycleHookTest extends BaseTest {

    private static final String TEST_SITE = "site-hook-integration";

    @Autowired
    private DeviceManager deviceManager;

    @Autowired
    private DeviceChannelManager deviceChannelManager;

    @Autowired
    private EventPlatformProperties eventPlatformProperties;

    @Autowired
    private EventRegistrationIdentityManager registrationIdentityManager;

    private String originalSiteId;

    @BeforeEach
    void configureSite() {
        originalSiteId = eventPlatformProperties.getSiteId();
        eventPlatformProperties.setSiteId(TEST_SITE);
    }

    @AfterEach
    void restoreSite() {
        eventPlatformProperties.setSiteId(originalSiteId);
    }

    @Test
    void gb28181DeviceAndChannelCrudHooksTrackRenameRotationDeleteAndReuse() {
        String deviceId = UniqueKeyFactory.deviceId();
        String channelId = UniqueKeyFactory.channelId();

        DeviceDTO device = new DeviceDTO();
        device.setDeviceId(deviceId);
        device.setName("Lobby Cam");
        device.setIp("192.0.2.10");
        device.setPort(5060);
        device.setServerIp("192.0.2.1");
        device.setType(1);
        Long pk = deviceManager.add(device);

        ResolvedEventSource devGen1 = registrationIdentityManager
            .resolveCurrentEventSource("GB28181", deviceId, null).orElseThrow();
        assertEquals(TEST_SITE, devGen1.siteId());
        assertEquals(RegistrationStatus.ACTIVE, devGen1.status());

        // Rename only must preserve registrationId.
        DeviceDTO rename = new DeviceDTO();
        rename.setName("Lobby Cam Renamed");
        deviceManager.updateById(pk, rename);
        assertEquals(devGen1.registrationId(),
            registrationIdentityManager.resolveCurrentEventSource("GB28181", deviceId, null)
                .orElseThrow().registrationId());

        // Create channel under devGen1.
        DeviceChannelDTO channel = new DeviceChannelDTO();
        channel.setDeviceId(deviceId);
        channel.setChannelId(channelId);
        channel.setName("Main Stream");
        Long channelPk = deviceChannelManager.add(channel);

        ResolvedEventSource chGen1 = registrationIdentityManager
            .resolveCurrentEventSource("GB28181", deviceId, channelId).orElseThrow();
        assertEquals(devGen1.registrationId(), chGen1.registrationId());

        // Channel rename must preserve channelRegistrationId.
        DeviceChannelDTO chRename = new DeviceChannelDTO();
        chRename.setName("Main Stream Renamed");
        deviceChannelManager.updateById(channelPk, chRename);
        assertEquals(chGen1.channelRegistrationId(),
            registrationIdentityManager.resolveCurrentEventSource("GB28181", deviceId, channelId)
                .orElseThrow().channelRegistrationId());

        // Delete channel -> DELETED row preserved; recreate mints fresh channelRegistrationId.
        DeviceChannelDTO chDel = new DeviceChannelDTO();
        chDel.setId(channelPk);
        deviceChannelManager.deleteOne(chDel);
        assertTrue(registrationIdentityManager.resolveCurrentEventSource("GB28181", deviceId, channelId).isEmpty());
        assertEquals(RegistrationStatus.DELETED,
            registrationIdentityManager.resolveEventSource(
                deviceId, channelId, devGen1.registrationId(), chGen1.channelRegistrationId())
                .orElseThrow().status());

        deviceChannelManager.add(channel);
        ResolvedEventSource chGen2 = registrationIdentityManager
            .resolveCurrentEventSource("GB28181", deviceId, channelId).orElseThrow();
        assertNotEquals(chGen1.channelRegistrationId(), chGen2.channelRegistrationId());

        // Change device IP -> rotates device registrationId AND retires active child channel chGen2.
        DeviceDTO ipChange = new DeviceDTO();
        ipChange.setIp("192.0.2.20");
        deviceManager.updateById(pk, ipChange);
        ResolvedEventSource devGen2 = registrationIdentityManager
            .resolveCurrentEventSource("GB28181", deviceId, null).orElseThrow();
        assertNotEquals(devGen1.registrationId(), devGen2.registrationId());
        assertEquals(RegistrationStatus.RETIRED,
            registrationIdentityManager.resolveEventSource(deviceId, null, devGen1.registrationId(), null)
                .orElseThrow().status());
        assertEquals(RegistrationStatus.RETIRED,
            registrationIdentityManager.resolveEventSource(
                deviceId, channelId, devGen1.registrationId(), chGen2.channelRegistrationId())
                .orElseThrow().status());

        // Delete device -> marks devGen2 DELETED; re-add mints devGen3.
        deviceManager.deleteDevice(deviceId);
        assertTrue(registrationIdentityManager.resolveCurrentEventSource("GB28181", deviceId, null).isEmpty());
        assertEquals(RegistrationStatus.DELETED,
            registrationIdentityManager.resolveEventSource(deviceId, null, devGen2.registrationId(), null)
                .orElseThrow().status());

        deviceManager.add(device);
        ResolvedEventSource devGen3 = registrationIdentityManager
            .resolveCurrentEventSource("GB28181", deviceId, null).orElseThrow();
        assertNotEquals(devGen2.registrationId(), devGen3.registrationId());
    }
}
