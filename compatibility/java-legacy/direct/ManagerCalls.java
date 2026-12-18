package io.github.lunasaw.voglander.manager.manager;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import io.github.lunasaw.voglander.manager.assembler.DeviceAssembler;
import io.github.lunasaw.voglander.manager.assembler.UserAssembler;
import io.github.lunasaw.voglander.manager.domaon.dto.DeviceDTO;
import io.github.lunasaw.voglander.manager.domaon.dto.MediaNodeDTO;
import io.github.lunasaw.voglander.manager.domaon.qo.MediaNodeQuery;
import io.github.lunasaw.voglander.repository.entity.DeviceDO;
import io.github.lunasaw.voglander.repository.entity.MediaNodeDO;
import io.github.lunasaw.voglander.repository.entity.MenuDO;
import io.github.lunasaw.voglander.repository.entity.UserDO;
import java.util.List;

/** Typed targets of the pre-DTO distribution's JVM bridges. No application bean or extra cache. */
final class ManagerCalls {
    private ManagerCalls() {}

    static DeviceDO getByDeviceId(DeviceManager self, String id) {
        DeviceDTO row = self.getByDeviceId(id);
        return row == null ? null : new DeviceAssembler().toDeviceDO(row);
    }

    static DeviceDTO getDeviceDTOByEntity(DeviceManager self, DeviceDO row) {
        return self.get(new DeviceAssembler().toDeviceDTO(row));
    }

    static List<DeviceDTO> listDeviceDTO(DeviceManager self, DeviceDO row) {
        return self.listDeviceDTO(row == null ? new DeviceDTO() : new DeviceAssembler().toDeviceDTO(row));
    }

    static Page<DeviceDTO> pageQuery(DeviceManager self, int page, int size, QueryWrapper<DeviceDO> query) {
        return query == null ? self.pageQuerySimple(page, size)
            : self.queryDevicePage(query.lambda().orderByDesc(DeviceDO::getCreateTime), page, size);
    }

    private static MediaNodeQuery criteria(MediaNodeDO node) {
        return node == null ? null : new MediaNodeQuery(node.getServerId(), node.getName(), node.getHost(),
            node.getEnabled(), node.getStatus());
    }

    static int deleteMediaNodeByCondition(MediaNodeManager self, MediaNodeDO row) {
        return self.deleteMediaNodeByCondition(criteria(row));
    }

    static MediaNodeDTO getMediaNodeDTOByEntity(MediaNodeManager self, MediaNodeDO row) {
        return self.getMediaNodeDTOByEntity(criteria(row));
    }

    static List<MediaNodeDTO> listMediaNodeDTO(MediaNodeManager self, MediaNodeDO row) {
        return self.listMediaNodeDTO(criteria(row));
    }

    static Page<MediaNodeDTO> pageQuery(MediaNodeManager self, int page, int size, QueryWrapper<MediaNodeDO> query) {
        return self.queryNodePage(page, size, query);
    }

    static UserDO getUserByUsername(UserManager self, String username) {
        return UserAssembler.toDO(self.getUserByUsername(username));
    }

    static List<MenuDO> getUserMenus(UserManager self, Long id) {
        return self.userMenuRows(id);
    }
}
