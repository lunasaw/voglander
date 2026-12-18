package io.github.lunasaw.voglander.manager.cascade;

import static org.mockito.Mockito.*;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import io.github.lunasaw.gb28181.common.entity.control.DeviceControlAlarm;
import io.github.lunasaw.gb28181.common.entity.control.DeviceControlGuard;
import io.github.lunasaw.gb28181.common.entity.control.DeviceControlRecordCmd;
import io.github.lunasaw.gb28181.common.entity.control.DeviceControlTeleBoot;
import io.github.lunasaw.voglander.intergration.wrapper.gb28181.cascade.CascadeControlHandler;
import io.github.lunasaw.voglander.intergration.wrapper.gb28181.server.command.alarm.VoglanderServerAlarmCommand;
import io.github.lunasaw.voglander.intergration.wrapper.gb28181.server.command.device.VoglanderServerDeviceCommand;
import io.github.lunasaw.voglander.intergration.wrapper.gb28181.server.command.guard.VoglanderServerGuardCommand;
import io.github.lunasaw.voglander.intergration.wrapper.gb28181.server.command.record.VoglanderServerRecordCommand;
import io.github.lunasaw.voglander.manager.domaon.dto.cascade.CascadeChannelDTO;
import io.github.lunasaw.voglander.manager.manager.CascadeChannelManager;
import io.github.lunasaw.voglander.common.enums.DeviceAgreementEnum;

@ExtendWith(MockitoExtension.class)
@DisplayName("CascadeControlHandler 单元测试")
class CascadeControlHandlerTest {

    @Mock
    CascadeChannelManager       cascadeChannelManager;
    @Mock
    VoglanderServerRecordCommand serverRecordCommand;
    @Mock
    VoglanderServerGuardCommand  serverGuardCommand;
    @Mock
    VoglanderServerAlarmCommand  serverAlarmCommand;
    @Mock
    VoglanderServerDeviceCommand serverDeviceCommand;
    @InjectMocks
    CascadeControlHandler        handler;

    private CascadeChannelDTO stubChannel(String platformId, String cascadeChannelId, DeviceAgreementEnum target) {
        CascadeChannelDTO ch = new CascadeChannelDTO();
        ch.setLocalDeviceId("onvif-real-gb-device");
        when(cascadeChannelManager.findBindingForActiveUpper(platformId, cascadeChannelId)).thenReturn(ch);
        when(cascadeChannelManager.forwardingTarget(ch)).thenReturn(target);
        return ch;
    }

    @Test
    void recordingControlForwardsGbOnly() {
        stubChannel("upper", "gb", DeviceAgreementEnum.GB28181_NVR);
        var command = new DeviceControlRecordCmd();
        command.setDeviceId("gb");
        command.setRecordCmd("Record");
        handler.onRecord("upper", command);
        verify(serverRecordCommand).controlDeviceRecord("onvif-real-gb-device", "Record");
    }

    @Test
    void legacyControlRejectsRegisteredOnvifAndUnknownProtocolAndWrongUpper() {
        stubChannel("upper", "assigned", DeviceAgreementEnum.ONVIF_IPC);
        var command = new DeviceControlTeleBoot();
        command.setDeviceId("assigned");
        command.setTeleBoot("Boot");
        handler.onTeleBoot("upper", command);
        handler.onTeleBoot("other", command);
        verifyNoInteractions(serverDeviceCommand);
        verify(cascadeChannelManager).findBindingForActiveUpper("other", "assigned");

        when(cascadeChannelManager.forwardingTarget(any())).thenReturn(null);
        handler.onTeleBoot("upper", command);
        verifyNoInteractions(serverDeviceCommand);
    }

    @Test
    @DisplayName("布防/撤防转发：找到通道后透传 guardCmd")
    void guard_forwards_to_real_device() {
        stubChannel("platform-A", "cascade-ch-01", DeviceAgreementEnum.GB28181_IPC);
        DeviceControlGuard cmd = new DeviceControlGuard();
        cmd.setDeviceId("cascade-ch-01");
        cmd.setGuardCmd("SetGuard");
        handler.onGuard("platform-A", cmd);
        verify(serverGuardCommand).controlDeviceGuard("onvif-real-gb-device", "SetGuard");
    }

    @Test
    @DisplayName("告警复位转发：找到通道后透传 method/type")
    void alarm_reset_forwards_to_real_device() {
        stubChannel("platform-A", "cascade-ch-01", DeviceAgreementEnum.GB28181_IPC);
        DeviceControlAlarm cmd = new DeviceControlAlarm();
        cmd.setDeviceId("cascade-ch-01");
        DeviceControlAlarm.AlarmInfo info = new DeviceControlAlarm.AlarmInfo();
        info.setAlarmMethod("1");
        info.setAlarmType("2");
        cmd.setAlarmInfo(info);
        handler.onAlarmReset("platform-A", cmd);
        verify(serverAlarmCommand).controlDeviceAlarm("onvif-real-gb-device", "1", "2");
    }

    @Test
    @DisplayName("远程重启转发：找到通道后透传 teleBoot")
    void teleboot_forwards_to_real_device() {
        stubChannel("platform-A", "cascade-ch-01", DeviceAgreementEnum.GB28181_IPC);
        DeviceControlTeleBoot cmd = new DeviceControlTeleBoot();
        cmd.setDeviceId("cascade-ch-01");
        cmd.setTeleBoot("Boot");
        handler.onTeleBoot("platform-A", cmd);
        verify(serverDeviceCommand).teleBoot("onvif-real-gb-device");
    }

    @Test
    @DisplayName("控制转发：通道不存在时全部不透传")
    void control_skips_when_channel_not_found() {
        DeviceControlGuard guard = new DeviceControlGuard();
        guard.setDeviceId("x");
        guard.setGuardCmd("SetGuard");
        handler.onGuard("p", guard);
        DeviceControlTeleBoot boot = new DeviceControlTeleBoot();
        boot.setDeviceId("x");
        handler.onTeleBoot("p", boot);
        verifyNoInteractions(serverGuardCommand, serverDeviceCommand);
    }
}
