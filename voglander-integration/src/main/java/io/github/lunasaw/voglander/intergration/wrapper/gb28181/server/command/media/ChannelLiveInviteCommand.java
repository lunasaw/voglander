package io.github.lunasaw.voglander.intergration.wrapper.gb28181.server.command.media;

import org.springframework.stereotype.Component;

import io.github.lunasaw.gb28181.common.entity.enums.StreamModeEnum;
import io.github.lunasaw.gb28181.common.transmit.cmd.CommandContext;
import io.github.lunasaw.gbproxy.server.entity.InviteRequest;
import io.github.lunasaw.gbproxy.server.transmit.cmd.DeviceSessionCache;
import io.github.lunasaw.gbproxy.server.transmit.cmd.ServerCommandSender;
import io.github.lunasaw.sip.common.entity.ToDevice;
import io.github.lunasaw.sip.common.service.ServerDeviceSupplier;
import lombok.RequiredArgsConstructor;

/** Sends the first channel live INVITE via the SDK's stateful dialog path. */
@Component
@RequiredArgsConstructor
class ChannelLiveInviteCommand {
    private final ServerCommandSender sender;
    private final ServerDeviceSupplier supplier;
    private final DeviceSessionCache sessions;

    String invite(String deviceId, String channelId, String ip, int port, StreamModeEnum mode) {
        ToDevice to = sessions.getToDevice(deviceId);
        if (to == null) {
            throw new IllegalArgumentException("设备未注册或已离线");
        }
        String target = channelId == null || channelId.isBlank() ? deviceId : channelId;
        // The cache returns a fresh target. Keep its registered transport address, and leave the
        // initial To tag to the remote response (RFC 3261 8.1.1.2). Do not edit the shared supplier.
        to.setUserId(target);
        var from = supplier.getServerFromDevice();
        var invite = new InviteRequest(target, mode, ip, port);
        invite.prepareVideo(to, from.getUserId());
        return sender.send(CommandContext.builder().role("server").commandType("INVITE")
            .fromDevice(from).toDevice(to).content(invite.getContent()).build());
    }
}
