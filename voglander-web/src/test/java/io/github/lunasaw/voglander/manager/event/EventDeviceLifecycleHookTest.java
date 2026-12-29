package io.github.lunasaw.voglander.manager.event;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.LocalDateTime;
import java.util.List;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.TestPropertySource;
import org.springframework.transaction.annotation.Transactional;

import io.github.lunasaw.voglander.BaseTest;
import io.github.lunasaw.voglander.client.domain.event.RegistrationStatus;
import io.github.lunasaw.voglander.client.domain.event.ResolvedEventSource;
import io.github.lunasaw.voglander.common.constant.device.DeviceConstant;
import io.github.lunasaw.voglander.manager.domaon.dto.DeviceChannelDTO;
import io.github.lunasaw.voglander.manager.domaon.dto.DeviceDTO;
import io.github.lunasaw.voglander.manager.manager.DeviceChannelManager;
import io.github.lunasaw.voglander.manager.manager.DeviceManager;
import io.github.lunasaw.voglander.manager.manager.OnvifDeviceManager;
import io.github.lunasaw.voglander.support.UniqueKeyFactory;

@DisplayName("PR-1 — DeviceManager & DeviceChannelManager & OnvifDeviceManager 换代身份钩子集成测试")
@Transactional
// Reserve the write transaction before the ONVIF read/insert sequence. A deferred SQLite
// snapshot cannot be upgraded if an asynchronous writer commits between those operations.
@TestPropertySource(properties = "spring.datasource.dynamic.datasource.master.url="
    + "jdbc:sqlite:${java.io.tmpdir}/voglander-lifecycle-${random.uuid}.db?busy_timeout=10000&transaction_mode=IMMEDIATE")
class EventDeviceLifecycleHookTest extends BaseTest {

    private static final String TEST_SITE = "site-hook-integration";

    @Autowired
    private DeviceManager deviceManager;

    @Autowired
    private DeviceChannelManager deviceChannelManager;

    @Autowired
    private OnvifDeviceManager onvifDeviceManager;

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
    void gb28181DeviceAndChannelCrudHooksTrackRenameLivenessBatchUpsertRotationDeleteAndReuse() {
        String deviceId = UniqueKeyFactory.deviceId();
        String channelId = UniqueKeyFactory.channelId();
        String batchCh1 = UniqueKeyFactory.channelId();
        String batchCh2 = UniqueKeyFactory.channelId();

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

        // Rename, patchLiveness, and patchOfflineTerminal MUST NOT rotate registrationId.
        DeviceDTO rename = new DeviceDTO();
        rename.setName("Lobby Cam Renamed");
        deviceManager.updateById(pk, rename);
        deviceManager.patchLiveness(deviceId, DeviceConstant.Status.ONLINE, LocalDateTime.now());
        deviceManager.patchOfflineTerminal(deviceId);
        assertEquals(devGen1.registrationId(),
            registrationIdentityManager.resolveCurrentEventSource("GB28181", deviceId, null)
                .orElseThrow().registrationId());

        // Create channel via add(), rename via updateDeviceChannel() -> preserves channelRegistrationId.
        DeviceChannelDTO channel = new DeviceChannelDTO();
        channel.setDeviceId(deviceId);
        channel.setChannelId(channelId);
        channel.setName("Main Stream");
        Long channelPk = deviceChannelManager.add(channel);

        ResolvedEventSource chGen1 = registrationIdentityManager
            .resolveCurrentEventSource("GB28181", deviceId, channelId).orElseThrow();
        assertEquals(devGen1.registrationId(), chGen1.registrationId());

        DeviceChannelDTO chPartialRename = new DeviceChannelDTO();
        chPartialRename.setId(channelPk);
        chPartialRename.setName("Main Stream Via updateDeviceChannel");
        deviceChannelManager.updateDeviceChannel(chPartialRename);
        assertEquals(chGen1.channelRegistrationId(),
            registrationIdentityManager.resolveCurrentEventSource("GB28181", deviceId, channelId)
                .orElseThrow().channelRegistrationId());

        // Changing channelId via updateDeviceChannel() marks old channel DELETED and mints new channelRegistrationId.
        String renamedChannelId = UniqueKeyFactory.channelId();
        DeviceChannelDTO chRebind = new DeviceChannelDTO();
        chRebind.setId(channelPk);
        chRebind.setDeviceId(deviceId);
        chRebind.setChannelId(renamedChannelId);
        chRebind.setName("Rebound Stream");
        deviceChannelManager.updateDeviceChannel(chRebind);
        assertTrue(registrationIdentityManager.resolveCurrentEventSource("GB28181", deviceId, channelId).isEmpty());
        assertEquals(RegistrationStatus.DELETED,
            registrationIdentityManager.resolveEventSource(
                deviceId, channelId, devGen1.registrationId(), chGen1.channelRegistrationId())
                .orElseThrow().status());
        ResolvedEventSource chRebound = registrationIdentityManager
            .resolveCurrentEventSource("GB28181", deviceId, renamedChannelId).orElseThrow();
        assertNotEquals(chGen1.channelRegistrationId(), chRebound.channelRegistrationId());

        // batchUpsert and batchUpsertWithStatus register channels under active parent generation.
        DeviceChannelDTO b1 = new DeviceChannelDTO();
        b1.setDeviceId(deviceId);
        b1.setChannelId(batchCh1);
        b1.setName("Batch Ch 1");
        assertEquals(1, deviceChannelManager.batchUpsert(List.of(b1)));
        ResolvedEventSource batchCh1Reg = registrationIdentityManager
            .resolveCurrentEventSource("GB28181", deviceId, batchCh1).orElseThrow();
        assertEquals(devGen1.registrationId(), batchCh1Reg.registrationId());

        DeviceChannelDTO b2 = new DeviceChannelDTO();
        b2.setDeviceId(deviceId);
        b2.setChannelId(batchCh2);
        b2.setName("Batch Ch 2");
        assertEquals(1, deviceChannelManager.batchUpsertWithStatus(deviceId, List.of(b2)));
        ResolvedEventSource batchCh2Reg = registrationIdentityManager
            .resolveCurrentEventSource("GB28181", deviceId, batchCh2).orElseThrow();
        assertEquals(devGen1.registrationId(), batchCh2Reg.registrationId());

        // Change device IP -> rotates device registrationId AND retires all active child channels.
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
                deviceId, batchCh1, devGen1.registrationId(), batchCh1Reg.channelRegistrationId())
                .orElseThrow().status());
        assertEquals(RegistrationStatus.RETIRED,
            registrationIdentityManager.resolveEventSource(
                deviceId, batchCh2, devGen1.registrationId(), batchCh2Reg.channelRegistrationId())
                .orElseThrow().status());

        // deleteBatchByIds marks devGen2 DELETED; re-add mints devGen3.
        assertTrue(deviceManager.deleteBatchByIds(List.of(pk)));
        assertTrue(registrationIdentityManager.resolveCurrentEventSource("GB28181", deviceId, null).isEmpty());
        assertEquals(RegistrationStatus.DELETED,
            registrationIdentityManager.resolveEventSource(deviceId, null, devGen2.registrationId(), null)
                .orElseThrow().status());

        deviceManager.add(device);
        ResolvedEventSource devGen3 = registrationIdentityManager
            .resolveCurrentEventSource("GB28181", deviceId, null).orElseThrow();
        assertNotEquals(devGen2.registrationId(), devGen3.registrationId());
    }

    @Test
    void deviceManagerRenameOrStatusUpdateDoesNotSpuriouslyRotateOnvifRegistration() {
        String endpoint = "http://192.0.2.55:8080/onvif/device_service";
        OnvifDeviceManager.Registration cam = onvifDeviceManager.save(null, "East Gate", "node-east", endpoint);
        String deviceId = "onvif-" + cam.id();

        ResolvedEventSource gen1 = registrationIdentityManager
            .resolveCurrentEventSource("ONVIF", deviceId, null).orElseThrow();

        DeviceDTO asset = deviceManager.getByDeviceId(deviceId);
        // Renaming or updating status via DeviceManager must preserve OnvifDeviceManager's registrationId!
        DeviceDTO patch = new DeviceDTO();
        patch.setName("East Gate Updated Via DeviceManager");
        patch.setStatus(DeviceConstant.Status.ONLINE);
        deviceManager.updateById(asset.getId(), patch);
        deviceManager.patchLiveness(deviceId, DeviceConstant.Status.ONLINE, LocalDateTime.now());

        assertEquals(gen1.registrationId(),
            registrationIdentityManager.resolveCurrentEventSource("ONVIF", deviceId, null)
                .orElseThrow().registrationId());

        // Cleanup ONVIF registration inside transaction.
        onvifDeviceManager.delete(cam.id());
        assertEquals(RegistrationStatus.DELETED,
            registrationIdentityManager.resolveEventSource(deviceId, null, gen1.registrationId(), null)
                .orElseThrow().status());
    }
}
