package io.github.lunasaw.voglander.intergration.wrapper.gb28181.cascade;

import java.util.Objects;
import io.github.lunasaw.gb28181.common.entity.control.DeviceControlAlarm;
import io.github.lunasaw.gb28181.common.entity.control.DeviceControlBase;
import io.github.lunasaw.gb28181.common.entity.control.DeviceControlGuard;
import io.github.lunasaw.gb28181.common.entity.control.DeviceControlIFame;
import io.github.lunasaw.gb28181.common.entity.control.DeviceControlPosition;
import io.github.lunasaw.gb28181.common.entity.control.DeviceControlRecordCmd;
import io.github.lunasaw.sip.common.transmit.SipSender;
import io.github.lunasaw.sip.common.utils.XmlUtils;
import io.github.lunasaw.voglander.common.enums.DeviceAgreementEnum;
import io.github.lunasaw.voglander.manager.domaon.dto.cascade.CascadeChannelDTO;
import io.github.lunasaw.voglander.manager.manager.CascadeChannelManager;
import io.github.lunasaw.voglander.manager.manager.CascadePlatformManager;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Component;

/** 两段独立的 MESSAGE。仅复制控制所需字段，向上恢复对外编码及上级 SN。 */
@Slf4j
@Component
@RequiredArgsConstructor
@ConditionalOnProperty(name = "sip.client.enabled", havingValue = "true")
public class CascadeControlRelay {
    private final CascadeChannelGuard commands;
    private final CascadePlatformManager platforms;
    private final CascadeChannelManager channels;
    private final CascadeDeviceSupplier devices;

    @Async("sipNotifierExecutor")
    public void forward(String upper, CascadeChannelDTO binding, DeviceControlBase command) {
        String target = command.getDeviceId();
        String sn = command.getSn();
        if (sn == null || !sn.matches("[0-9]{1,10}") || !stillBound(upper, target, binding)) return;
        String local = binding.getLocalChannelId();
        boolean report = !(command instanceof DeviceControlIFame);
        var outcome = commands.execute(binding.getLocalDeviceId(), local, report,
            lowerSn -> translate(command, local, lowerSn));
        if (!report || !stillBound(upper, target, binding)) return;
        var peer = platforms.getByPlatformId(upper);
        if (!CascadePlatformManager.isActiveUpper(peer)) return;
        var response = new CascadeGuardResult(sn, target,
            outcome == CascadeChannelGuard.Outcome.EXECUTED ? "OK" : "ERROR");
        try {
            var to = devices.buildToDevice(peer);
            SipSender.doMessageRequest(devices.buildFromDevice(peer), to, XmlUtils.toString(to.getCharset(), response), null, null);
        } catch (RuntimeException failure) {
            log.warn("级联控制结果发送失败: type={}", failure.getClass().getSimpleName());
        }
    }

    private boolean stillBound(String upper, String target, CascadeChannelDTO previous) {
        var current = channels.findBindingForActiveUpper(upper, target);
        if (current == null || !Integer.valueOf(1).equals(current.getEnabled())
            || !Objects.equals(current.getId(), previous.getId())
            || !Objects.equals(current.getLocalDeviceId(), previous.getLocalDeviceId())
            || !Objects.equals(current.getLocalChannelId(), previous.getLocalChannelId())) return false;
        var kind = channels.forwardingTarget(current);
        return kind == DeviceAgreementEnum.GB28181_IPC || kind == DeviceAgreementEnum.GB28181_NVR;
    }

    static DeviceControlBase translate(DeviceControlBase input, String channel, String serial) {
        if (input instanceof DeviceControlGuard guard) {
            if (!"SetGuard".equals(guard.getGuardCmd()) && !"ResetGuard".equals(guard.getGuardCmd())) return null;
            var out = new DeviceControlGuard("DeviceControl", serial, channel);
            out.setGuardCmd(guard.getGuardCmd());
            return out;
        }
        if (input instanceof DeviceControlRecordCmd record) {
            if (!"Record".equals(record.getRecordCmd()) && !"StopRecord".equals(record.getRecordCmd())) return null;
            var out = new DeviceControlRecordCmd("DeviceControl", serial, channel);
            out.setRecordCmd(record.getRecordCmd());
            return out;
        }
        if (input instanceof DeviceControlAlarm alarm && "ResetAlarm".equals(alarm.getAlarmCmd())) {
            var out = new DeviceControlAlarm("DeviceControl", serial, channel);
            out.setAlarmCmd("ResetAlarm");
            out.setAlarmInfo(alarm.getAlarmInfo());
            return out;
        }
        if (input instanceof DeviceControlIFame frame && "Send".equals(frame.getIFameCmd())) {
            var out = new DeviceControlIFame("DeviceControl", serial, channel);
            out.setIFameCmd("Send");
            return out;
        }
        if (input instanceof DeviceControlPosition home && home.getHomePosition() != null) {
            var value = home.getHomePosition();
            if (!"0".equals(value.getEnabled()) && !"1".equals(value.getEnabled())) return null;
            var out = new DeviceControlPosition("DeviceControl", serial, channel);
            out.setHomePosition(value);
            return out;
        }
        return null;
    }
}
