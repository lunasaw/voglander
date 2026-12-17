import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import io.github.lunasaw.voglander.manager.manager.DeviceChannelManager;
import io.github.lunasaw.voglander.manager.manager.DeviceConfigManager;
import io.github.lunasaw.voglander.manager.manager.DeviceManager;
import io.github.lunasaw.voglander.manager.manager.MediaNodeManager;
import io.github.lunasaw.voglander.manager.manager.UserManager;
import io.github.lunasaw.voglander.repository.entity.DeviceChannelDO;
import io.github.lunasaw.voglander.repository.entity.DeviceDO;
import io.github.lunasaw.voglander.repository.entity.MediaNodeDO;
import io.github.lunasaw.voglander.web.api.device.DeviceController;
import io.github.lunasaw.voglander.web.api.device.map.DeviceMapController;
import io.github.lunasaw.voglander.web.api.medianode.MediaNodeController;
import org.springframework.jdbc.core.JdbcTemplate;

/** Compile only against the previous distribution. The harness owns the disposable rows. */
public final class PreviousClient {
    private static void check(boolean value, String operation) {
        if (!value) throw new AssertionError(operation);
        System.out.println("PASS " + operation);
    }

    public static void run(JdbcTemplate jdbc) {
        DeviceManager devices = new DeviceManager();
        DeviceDO device = devices.getByDeviceId("abi-device");
        check("abi-camera".equals(device.getName()), "device by key");
        check(devices.getByDeviceId("abi-absent") == null, "absent device");
        try {
            devices.getByDeviceId(" ");
            throw new AssertionError("blank key accepted");
        } catch (IllegalArgumentException expected) {
            check("设备ID不能为空".equals(expected.getMessage()), "blank key rejected");
        }
        DeviceDO filter = new DeviceDO();
        filter.setDeviceId("abi-device");
        check(device.getId().equals(devices.getDeviceDTOByEntity(filter).getId()), "device by entity");
        check(devices.listDeviceDTO(filter).size() == 1, "filtered devices");
        check(devices.list().stream().anyMatch(row -> device.getId().equals(row.getId())), "raw devices");
        check(devices.pageQuery(1, 2, new QueryWrapper<DeviceDO>().likeRight("name", "abi-cam")
            .ne("device_id", "abi-other")).getTotal() == 1, "device wrapper");
        DeviceController web = new DeviceController();
        check(web.getByEntity(filter).isSuccess(), "device detail");
        check(web.list(filter).isSuccess(), "device list");
        check(web.listPageByEntity(1, 2, filter).isSuccess(), "device page");
        check(Long.valueOf(1).equals(web.getAccountByEntity(filter).getData()), "device count");
        filter.setDeviceId("abi-absent");
        check(web.getByEntity(filter).isError(), "missing device rejected");

        MediaNodeManager nodes = new MediaNodeManager();
        MediaNodeDO node = nodes.getByServerId("abi-node");
        check(!node.getEnabled() && node.getHookEnabled(), "raw flags");
        check(node.getServerId().equals(nodes.getById(node.getId()).getServerId()), "node by id");
        MediaNodeDO where = new MediaNodeDO();
        where.setServerId("abi-node");
        check(node.getId().equals(nodes.getMediaNodeDTOByEntity(where).getId()), "node exact");
        check(nodes.listMediaNodeDTO(where).size() == 1, "filtered nodes");
        check(nodes.pageQuery(1, 2, new QueryWrapper<MediaNodeDO>()
            .in("server_id", "abi-node", "abi-other")).getTotal() == 2, "node wrapper");
        MediaNodeController media = new MediaNodeController();
        check(media.getByEntity(where).isSuccess(), "node detail");
        check(media.list(where).isSuccess(), "node list");
        check(media.listPageByEntity(1, 2, where).isSuccess(), "node page");
        check(media.deleteByCondition(new MediaNodeDO()).isError(), "web empty delete refused");
        check(nodes.deleteMediaNodeByCondition(new MediaNodeDO()) == -1, "empty delete refused");
        check(nodes.getById(node.getId()) != null, "refused delete retained row");
        check(nodes.deleteMediaNodeByCondition(where) == 1, "target delete");
        check(nodes.getById(node.getId()) == null && nodes.getByServerId("abi-other") != null, "delete readback");

        DeviceChannelManager channels = new DeviceChannelManager();
        DeviceChannelDO condition = new DeviceChannelDO();
        condition.setDeviceId("abi-device");
        check(channels.getByDeviceId("abi-device", "abi-channel") != null, "channel by key");
        check(channels.getDeviceChannelDTOByEntity(condition) != null, "channel by entity");
        check(channels.listDeviceChannelDTO(condition).size() == 1, "channel list");
        check(channels.pageQuery(1, 2, new QueryWrapper<DeviceChannelDO>()
            .eq("device_id", "abi-device")).getTotal() == 1, "channel page");
        check(new DeviceConfigManager().getByKey("9876543", "abi-absent") == null, "missing config");
        check(new UserManager().getUserByUsername("abi-absent") == null, "missing user");
        DeviceMapController map = new DeviceMapController(null, jdbc, null, null, null, "UNKNOWN", "");
        check(map.forbidden().getStatusCode().value() == 403, "map constructor and denial");
    }
}
