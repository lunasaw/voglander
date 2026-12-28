package io.github.lunasaw.voglander.intergration.wrapper.gb28181.server.command;

import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicInteger;

import org.springframework.stereotype.Component;

import io.github.lunasaw.gb28181.common.entity.enums.CmdTypeEnum;
import io.github.lunasaw.gb28181.common.entity.enums.StreamModeEnum;
import io.github.lunasaw.gb28181.common.entity.query.DeviceRecordQuery;
import io.github.lunasaw.gb28181.common.transmit.cmd.CommandContext;
import io.github.lunasaw.gb28181.common.entity.enums.InviteSessionNameEnum;
import io.github.lunasaw.gbproxy.server.entity.InviteEntity;
import io.github.lunasaw.gbproxy.server.entity.InviteRequest;
import io.github.lunasaw.voglander.intergration.wrapper.gb28181.cascade.CascadeLiveSource;
import io.github.lunasaw.gbproxy.server.transmit.cmd.DeviceSessionCache;
import io.github.lunasaw.gbproxy.server.transmit.cmd.ServerCommandSender;
import io.github.lunasaw.sip.common.entity.ToDevice;
import io.github.lunasaw.sip.common.service.ServerDeviceSupplier;
import lombok.RequiredArgsConstructor;

/** Channel-addressed archive commands missing from the gateway envelope in 1.8.7. */
@Component
@RequiredArgsConstructor
public class ChannelArchiveCommand {
    private final ServerCommandSender sender;
    private final ServerDeviceSupplier supplier;
    private final DeviceSessionCache sessions;
    private final AtomicInteger serial = new AtomicInteger(ThreadLocalRandom.current().nextInt(100_000, 999_999));

    public String query(String deviceId, String channelId, String startTime, String endTime) {
        String sn = reserveQuerySn();
        sendQuery(deviceId, channelId, startTime, endTime, sn);
        return sn;
    }

    public String reserveQuerySn() {
        return Integer.toString(serial.updateAndGet(n -> n >= 999_999 ? 100_000 : n + 1));
    }

    public void sendQuery(String deviceId, String channelId, String startTime, String endTime, String sn) {
        DeviceRecordQuery query = new DeviceRecordQuery(CmdTypeEnum.RECORD_INFO.getType(), sn, channelId);
        query.setStartTime(startTime);
        query.setEndTime(endTime);
        sender.send(address(deviceId, deviceId, "MESSAGE").body(query).build());
    }

    public String invite(String deviceId, String channelId, String ip, int port, StreamModeEnum mode,
                         String startTime, String endTime) {
        return invite(deviceId, channelId, ip, port, mode, startTime, endTime,
            new CascadeLiveSource.ArchiveOptions(0, false, null));
    }

    public String invite(String deviceId, String channelId, String ip, int port, StreamModeEnum mode,
                         String startTime, String endTime, CascadeLiveSource.ArchiveOptions options) {
        var request = new InviteRequest(channelId, mode, ip, port, startTime, endTime);
        var command = address(deviceId, channelId, "INVITE").build();
        request.prepareVideo(command.getToDevice(), command.getFromDevice().getUserId());
        var purpose = options.download() ? InviteSessionNameEnum.DOWNLOAD : InviteSessionNameEnum.PLAY_BACK;
        command.setContent(InviteEntity.getArchiveBody(purpose, mode, channelId, ip, port, request.getSsrc(),
            startTime, endTime, options.recordType(), options.speed()).toString());
        return sender.send(command);
    }

    private CommandContext.CommandContextBuilder address(String deviceId, String channelId, String kind) {
        ToDevice to = sessions.getToDevice(deviceId);
        if (to == null) {
            throw new IllegalArgumentException("设备未注册或已离线");
        }
        // The session cache creates a new ToDevice from the snapshot.
        to.setUserId(channelId);
        return CommandContext.builder().role("server").commandType(kind)
            .fromDevice(supplier.getServerFromDevice()).toDevice(to);
    }
}
