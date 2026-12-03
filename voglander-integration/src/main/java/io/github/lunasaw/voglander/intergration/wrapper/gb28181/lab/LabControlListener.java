package io.github.lunasaw.voglander.intergration.wrapper.gb28181.lab;

import java.util.HashMap;
import java.util.Map;

import io.github.lunasaw.gb28181.common.entity.control.*;
import io.github.lunasaw.gb28181.common.entity.control.instruction.PTZInstructionFormat;
import io.github.lunasaw.gb28181.common.entity.control.instruction.enums.PresetControlEnum;
import io.github.lunasaw.gbproxy.client.api.ControlListener;
import io.github.lunasaw.voglander.common.event.SseRelayEvent;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Component;

/**
 * Lab 控制监听器：把平台下发到设备 UA 的控制指令推 SSE clientcmd.*。
 * ControlListener 是多实例观察者，与 CascadeControlHandler 可共存。
 */
@Slf4j
@Component
@RequiredArgsConstructor
@ConditionalOnProperty(name = "voglander.protocol-lab.enabled", havingValue = "true")
public class LabControlListener implements ControlListener {

    private final ApplicationEventPublisher eventPublisher;
    private final LabCommandState commandState;
    private final LabChannelHolder channels;
    private final io.github.lunasaw.voglander.intergration.wrapper.gb28181.config.properties.VoglanderSipClientProperties client;

    @Override
    public void onPtzControl(String platformId, DeviceControlPtz cmd) {
        Map<String, Object> data = new HashMap<>();
        data.put("platformId", platformId);
        data.put("channelId", cmd.getDeviceId() != null ? cmd.getDeviceId() : "");
        String hex = cmd.getPtzCmd() != null ? cmd.getPtzCmd() : "";
        data.put("ptzCmd", hex);
        if (hex.matches("[a-fA-F0-9]{16}")) {
            PTZInstructionFormat instruction = PTZInstructionFormat.fromHexString(hex);
            PresetControlEnum operation = PresetControlEnum.getByCode(instruction.getInstructionCode());
            if (operation != null) {
                int preset = Byte.toUnsignedInt(instruction.getData2());
                if (instruction.isValid() && PresetControlEnum.isValidPresetNumber(preset)
                    && channels.ownsChannel(client.getClientId(), cmd.getDeviceId())) {
                    data.put("ts", System.currentTimeMillis());
                    eventPublisher.publishEvent(new SseRelayEvent("clientcmd.preset",
                        commandState.applyPreset(cmd.getDeviceId(), operation, preset, data)));
                }
                return;
            }
        }
        Map<String, Object> parsed = PtzCmdParser.parse(hex);
        data.put("parsed", parsed);
        data.put("moving", parsed.containsKey("direction") && !"STOP".equals(parsed.get("direction")));
        data.put("ts", System.currentTimeMillis());
        publish("clientcmd.ptz", data);
    }

    @Override
    public void onTeleBoot(String platformId, DeviceControlTeleBoot cmd) {
        publish("clientcmd.reboot", simple(platformId, cmd.getDeviceId()));
    }

    @Override
    public void onRecord(String platformId, DeviceControlRecordCmd cmd) {
        Map<String, Object> data = simple(platformId, cmd.getDeviceId());
        String command = cmd.getRecordCmd() != null ? cmd.getRecordCmd() : "";
        data.put("recordCmd", command);
        data.put("recording", "Record".equalsIgnoreCase(command));
        publish("clientcmd.record", data);
    }

    @Override
    public void onGuard(String platformId, DeviceControlGuard cmd) {
        Map<String, Object> data = simple(platformId, cmd.getDeviceId());
        String command = cmd.getGuardCmd() != null ? cmd.getGuardCmd() : "";
        data.put("guardCmd", command);
        data.put("armed", "SetGuard".equalsIgnoreCase(command));
        publish("clientcmd.guard", data);
    }

    @Override
    public void onAlarmReset(String platformId, DeviceControlAlarm cmd) {
        publish("clientcmd.alarmreset", simple(platformId, cmd.getDeviceId()));
    }

    @Override
    public void onIFrame(String platformId, DeviceControlIFame cmd) {
        publish("clientcmd.iframe", simple(platformId, cmd.getDeviceId()));
    }

    private Map<String, Object> simple(String platformId, String channelId) {
        Map<String, Object> d = new HashMap<>();
        d.put("platformId", platformId != null ? platformId : "");
        d.put("channelId", channelId != null ? channelId : "");
        d.put("ts", System.currentTimeMillis());
        return d;
    }

    private void publish(String topic, Map<String, Object> data) {
        log.debug("Lab 收到控制指令, topic={}", topic);
        Map<String, Object> state = commandState.record(topic.substring("clientcmd.".length()), data);
        eventPublisher.publishEvent(new SseRelayEvent(topic, state));
    }
}
