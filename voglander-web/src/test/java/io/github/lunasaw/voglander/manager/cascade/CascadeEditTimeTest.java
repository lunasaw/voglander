package io.github.lunasaw.voglander.manager.cascade;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.LocalDateTime;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;

import io.github.lunasaw.voglander.BaseTest;
import io.github.lunasaw.voglander.manager.domaon.dto.cascade.CascadeChannelDTO;
import io.github.lunasaw.voglander.manager.domaon.dto.cascade.CascadePlatformDTO;
import io.github.lunasaw.voglander.manager.manager.CascadeChannelManager;
import io.github.lunasaw.voglander.manager.manager.CascadePlatformManager;
import io.github.lunasaw.voglander.support.UniqueKeyFactory;

class CascadeEditTimeTest extends BaseTest {

    // 用历史记录验证秒级时间精度下的编辑，无需等待时钟跳秒。
    private static final LocalDateTime CREATED = LocalDateTime.of(2020, 1, 2, 3, 4, 5);
    private static final LocalDateTime UPDATED = CREATED.plusDays(1);

    @Autowired
    private CascadePlatformManager platforms;
    @Autowired
    private CascadeChannelManager channels;
    @Autowired
    private JdbcTemplate jdbc;

    @Test
    void platformEditRefreshesTime() {
        CascadePlatformDTO original = addPlatform();
        CascadePlatformDTO patch = new CascadePlatformDTO();
        patch.setId(original.getId());
        patch.setPlatformPort(19993);
        patch.setCreateTime(UPDATED);
        patch.setUpdateTime(UPDATED);

        assertTrue(platforms.update(patch));

        CascadePlatformDTO saved = platforms.getById(original.getId());
        assertEquals(19993, saved.getPlatformPort());
        assertEquals(original.getPlatformId(), saved.getPlatformId());
        assertTrue(saved.getUpdateTime().isAfter(original.getUpdateTime()));
        assertEquals(original.getCreateTime(), saved.getCreateTime());
    }

    @Test
    void channelEditRefreshesTime() {
        CascadeChannelDTO original = addChannel();
        CascadeChannelDTO patch = new CascadeChannelDTO();
        patch.setId(original.getId());
        patch.setCascadeName("Edited");
        patch.setCreateTime(UPDATED);
        patch.setUpdateTime(UPDATED);

        assertTrue(channels.update(patch));

        CascadeChannelDTO saved = channels.getById(original.getId());
        assertEquals("Edited", saved.getCascadeName());
        assertEquals(original.getLocalChannelId(), saved.getLocalChannelId());
        assertTrue(saved.getUpdateTime().isAfter(original.getUpdateTime()));
        assertEquals(original.getCreateTime(), saved.getCreateTime());
    }

    @Test
    void rejectedChannelEditLeavesRowUnchanged() {
        CascadeChannelDTO original = addChannel();
        CascadeChannelDTO patch = new CascadeChannelDTO();
        patch.setId(original.getId());
        patch.setPlatformId(UniqueKeyFactory.deviceId());
        patch.setCascadeName("Rejected");

        assertThrows(IllegalArgumentException.class, () -> channels.update(patch));
        assertEquals(original, channels.getById(original.getId()));
    }

    @Test
    void missingTargetsLeaveExistingRowsUnchanged() {
        CascadePlatformDTO platform = addPlatform();
        CascadeChannelDTO channel = addChannel();
        CascadePlatformDTO platformPatch = new CascadePlatformDTO();
        platformPatch.setId(-1L);
        platformPatch.setPlatformPort(19993);
        CascadeChannelDTO channelPatch = new CascadeChannelDTO();
        channelPatch.setId(-1L);
        channelPatch.setCascadeName("Missing");

        assertFalse(platforms.update(platformPatch));
        assertFalse(channels.update(channelPatch));
        assertEquals(platform, platforms.getById(platform.getId()));
        assertEquals(channel, channels.getById(channel.getId()));
    }

    private CascadePlatformDTO addPlatform() {
        CascadePlatformDTO dto = new CascadePlatformDTO();
        dto.setPlatformId(UniqueKeyFactory.deviceId());
        dto.setPlatformIp("127.0.0.1");
        dto.setPlatformPort(19991);
        dto.setPlatformDomain("3402000000");
        dto.setLocalClientId(UniqueKeyFactory.deviceId());
        dto.setCreateTime(CREATED);
        dto.setUpdateTime(UPDATED);
        return platforms.getById(platforms.add(dto));
    }

    private CascadeChannelDTO addChannel() {
        CascadeChannelDTO dto = new CascadeChannelDTO();
        dto.setPlatformId(UniqueKeyFactory.deviceId());
        String registrationId = UUID.randomUUID().toString();
        dto.setLocalDeviceId("onvif-" + registrationId);
        jdbc.update("INSERT INTO tb_device (device_id, type, ip, port, server_ip) VALUES (?, 3, ?, 80, ?)",
            dto.getLocalDeviceId(), "127.0.0.1", "cascade-test");
        jdbc.update("INSERT INTO tb_onvif_device (id, label, server_id, endpoint) VALUES (?, ?, ?, ?)",
            registrationId, "cascade-test", "cascade-test", "http://127.0.0.1/" + registrationId);
        dto.setLocalChannelId(dto.getLocalDeviceId());
        dto.setCascadeChannelId("34020000001310000001");
        dto.setCascadeName("Original");
        dto.setCreateTime(CREATED);
        dto.setUpdateTime(UPDATED);
        return channels.getById(channels.add(dto));
    }
}
