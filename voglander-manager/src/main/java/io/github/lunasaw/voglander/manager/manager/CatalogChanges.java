package io.github.lunasaw.voglander.manager.manager;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import io.github.lunasaw.voglander.manager.assembler.DeviceChannelAssembler;
import io.github.lunasaw.voglander.manager.domaon.dto.DeviceChannelDTO;
import io.github.lunasaw.voglander.repository.entity.DeviceChannelDO;

/** 根据同一台设备的目录快照计算写入内容。快照读取、事务和冲突处理仍由 Manager 控制。 */
final class CatalogChanges {
    private final List<DeviceChannelDO> inserts;
    private final List<DeviceChannelDO> updates;

    private CatalogChanges(List<DeviceChannelDO> inserts, List<DeviceChannelDO> updates) {
        this.inserts = inserts;
        this.updates = updates;
    }

    List<DeviceChannelDO> inserts() {
        return inserts;
    }

    List<DeviceChannelDO> updates() {
        return updates;
    }

    /** 后一条覆盖内容，处理顺序仍按通道首次出现的位置。 */
    static Map<String, DeviceChannelDTO> index(List<DeviceChannelDTO> entries) {
        Map<String, DeviceChannelDTO> channels = new LinkedHashMap<>();
        for (var entry : entries) {
            if (entry != null && entry.getChannelId() != null) {
                channels.put(entry.getChannelId(), entry);
            }
        }
        return channels;
    }

    static CatalogChanges plan(Map<String, DeviceChannelDTO> incoming, Map<String, DeviceChannelDO> snapshot,
                               DeviceChannelAssembler assembler, LocalDateTime now) {
        List<DeviceChannelDO> inserts = new ArrayList<>();
        List<DeviceChannelDO> updates = new ArrayList<>();
        for (var entry : incoming.entrySet()) {
            var previous = snapshot.get(entry.getKey());
            var target = assembler.dtoToDo(entry.getValue());
            target.setUpdateTime(now);
            if (previous == null) {
                target.setCreateTime(now);
                target.setMissingCount(0);
                inserts.add(target);
            } else {
                target.setId(previous.getId());
                updates.add(target);
            }
        }
        return new CatalogChanges(inserts, updates);
    }

    static List<Long> missingIds(Set<String> present, Map<String, DeviceChannelDO> snapshot) {
        return snapshot.entrySet().stream()
            .filter(entry -> !present.contains(entry.getKey()))
            .map(entry -> entry.getValue().getId())
            .toList();
    }
}
