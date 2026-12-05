package io.github.lunasaw.voglander.intergration.wrapper.gb28181.server.command.ptz;

import java.util.Objects;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

import com.luna.common.text.RandomStrUtil;

import io.github.lunasaw.gb28181.common.entity.control.DeviceControlPtz;
import io.github.lunasaw.gb28181.common.entity.control.instruction.builder.PTZInstructionBuilder;
import io.github.lunasaw.gb28181.common.entity.control.instruction.enums.PresetControlEnum;
import io.github.lunasaw.gb28181.common.entity.control.instruction.enums.PTZControlEnum;
import io.github.lunasaw.gb28181.common.entity.enums.CmdTypeEnum;
import io.github.lunasaw.gb28181.common.transmit.cmd.CommandContext;
import io.github.lunasaw.gb28181.common.transmit.cmd.CommandStrategyFactory;
import io.github.lunasaw.gbproxy.server.transmit.cmd.DeviceSessionCache;
import io.github.lunasaw.sip.common.entity.ToDevice;
import io.github.lunasaw.sip.common.service.ServerDeviceSupplier;
import io.github.lunasaw.sipgateway.core.api.CommandMapping;
import io.github.lunasaw.sipgateway.core.api.envelope.GatewayCommand;
import lombok.RequiredArgsConstructor;

/** The SIP destination is the registered parent; DeviceID inside the XML is the catalog channel. */
@Component
@RequiredArgsConstructor
public class ChannelPresetSipAdapter {

    public static final String TYPE = "gb28181.Control.ChannelPreset";
    public static final String PTZ_TYPE = "gb28181.Control.ChannelPtz";
    private final ObjectProvider<DeviceSessionCache> sessions;
    private final ObjectProvider<CommandStrategyFactory> factories;
    private final ServerDeviceSupplier deviceSupplier;

    @CommandMapping(TYPE)
    public String send(GatewayCommand command) {
        Object channelValue = command.payload().get("channelId");
        Object presetValue = command.payload().get("presetId");
        if (!(channelValue instanceof String channel) || !channel.matches("[0-9]{20}")
            || !(presetValue instanceof Integer preset) || !PresetControlEnum.isValidPresetNumber(preset)) {
            throw new IllegalArgumentException("预置位通道或编号无效");
        }
        PresetControlEnum action = switch (String.valueOf(command.payload().get("action"))) {
            case "SET" -> PresetControlEnum.SET_PRESET;
            case "GOTO" -> PresetControlEnum.CALL_PRESET;
            case "DEL" -> PresetControlEnum.DELETE_PRESET;
            default -> throw new IllegalArgumentException("预置位操作无效");
        };
        return sendToParent(command.deviceId(), channel,
            PTZInstructionBuilder.create().address(1).addPresetControl(action, preset).buildToHex());
    }

    @CommandMapping(PTZ_TYPE)
    public String sendPtz(GatewayCommand command) {
        Object channelValue = command.payload().get("channelId");
        if (!(channelValue instanceof String channel) || !channel.matches("[0-9]{20}")) {
            throw new IllegalArgumentException("云台通道编号无效");
        }
        if (command.payload().get("hex") instanceof String hex) {
            if (!hex.matches("[A-Fa-f0-9]{16}")
                || !io.github.lunasaw.gb28181.common.entity.control.instruction.PTZInstructionFormat.fromHexString(hex).isValid()) {
                throw new IllegalArgumentException("无效的国标云台报文");
            }
            return sendToParent(command.deviceId(), channel, hex);
        }
        PTZControlEnum control = PTZControlEnum.valueOf(String.valueOf(command.payload().get("direction")));
        Object rawSpeed = command.payload().get("speed");
        if (!(rawSpeed instanceof Number speedNumber)) throw new IllegalArgumentException("云台速度无效");
        int speed = speedNumber.intValue();
        if (control != PTZControlEnum.STOP && (speed < 1 || speed > 255)) {
            throw new IllegalArgumentException("云台速度无效");
        }
        var commandBuilder = PTZInstructionBuilder.create().address(1).addPTZControl(control)
            .horizontalSpeed(control.hasPanControl() ? speed : 0)
            .verticalSpeed(control.hasTiltControl() ? speed : 0)
            .zoomSpeed(control.hasZoomControl() ? Math.max(1, (speed * 15) / 255) : 0);
        return sendToParent(command.deviceId(), channel, commandBuilder.buildToHex());
    }

    private String sendToParent(String deviceId, String channel, String hex) {
        ToDevice peer = Objects.requireNonNull(sessions.getObject().getToDevice(deviceId), "设备未注册");
        DeviceControlPtz body = new DeviceControlPtz(CmdTypeEnum.DEVICE_CONTROL.getType(),
            RandomStrUtil.getValidationCode(), channel);
        body.setPtzInfo(new DeviceControlPtz.PtzInfo());
        body.setPtzCmd(hex);
        return factories.getObject().getStrategy("server", "MESSAGE").execute(
            CommandContext.builder().role("server").commandType("MESSAGE")
                .fromDevice(deviceSupplier.getServerFromDevice()).toDevice(peer).body(body).build());
    }
}
