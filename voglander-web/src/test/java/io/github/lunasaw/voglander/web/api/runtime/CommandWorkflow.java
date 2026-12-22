package io.github.lunasaw.voglander.web.api.runtime;

import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.luna.common.dto.ResultDTOUtils;
import io.github.lunasaw.voglander.client.service.device.DeviceCommandService;
import io.github.lunasaw.voglander.client.service.device.Gb28181DeviceCommandService;
import io.github.lunasaw.voglander.manager.assembler.AlarmAssembler;
import io.github.lunasaw.voglander.manager.manager.AlarmManager;
import io.github.lunasaw.voglander.manager.service.AlarmService;
import io.github.lunasaw.voglander.service.subscription.DeviceSubscriptionService;
import io.github.lunasaw.voglander.web.api.alarm.assembler.AlarmWebAssembler;
import io.github.lunasaw.voglander.web.api.alarm.controller.AlarmController;
import io.github.lunasaw.voglander.web.api.common.EnumController;
import io.github.lunasaw.voglander.web.api.device.DeviceSubscriptionController;
import io.github.lunasaw.voglander.web.api.device.controller.DeviceCmdController;
import io.github.lunasaw.voglander.web.api.ptz.assembler.PtzWebAssembler;
import io.github.lunasaw.voglander.web.api.ptz.controller.PtzController;
import io.github.lunasaw.voglander.web.api.pubcheck.HealthCheckController;
import static org.mockito.Mockito.*;
import static org.springframework.test.util.ReflectionTestUtils.setField;

class CommandWorkflow {
    void commandValidationAndProtocolRejections() throws Exception {
        var protocol = mock(Gb28181DeviceCommandService.class);
        var ptz = mock(DeviceCommandService.class);
        when(protocol.queryCatalog(anyString())).thenReturn(ResultDTOUtils.success(null));
        when(protocol.queryDeviceInfo(anyString())).thenReturn(ResultDTOUtils.success(null));
        when(protocol.queryDeviceStatus(anyString())).thenReturn(ResultDTOUtils.success(null));
        when(protocol.queryPreset(anyString())).thenReturn(ResultDTOUtils.success(null));
        when(protocol.queryMobilePosition(anyString(), any())).thenReturn(ResultDTOUtils.success(null));
        when(protocol.broadcast(anyString())).thenReturn(ResultDTOUtils.success(null));
        when(protocol.controlRecord(anyString(), anyBoolean())).thenReturn(ResultDTOUtils.success(null));
        when(protocol.reboot(anyString())).thenReturn(ResultDTOUtils.success(null));
        when(ptz.ptzControl(any())).thenReturn(ResultDTOUtils.success(null));
        var rejected = ResultDTOUtils.<Void>failure(500, "设备暂不可用", null);
        when(protocol.queryAlarm(any())).thenReturn(rejected);
        when(protocol.controlAlarm(anyString(), any(), any())).thenReturn(rejected);
        when(protocol.queryRecord(any())).thenReturn(rejected);
        when(protocol.setDeviceConfig(any())).thenReturn(rejected);
        var command = new DeviceCmdController();
        var controls = new PtzController();
        setField(command, "gbCommandService", protocol);
        setField(controls, "gbCommandService", protocol);
        setField(controls, "deviceCommandService", ptz);
        setField(controls, "ptzWebAssembler", new PtzWebAssembler());
        var api = new MockScenario(9147886, command, controls);
        for (int n = 2; n <= 19; n++) api.call(n);
        api.verify(18, 54);
        verify(protocol).broadcast(anyString());
        verify(protocol).queryCatalog(anyString());
        verify(protocol).queryDeviceInfo(anyString());
        verify(protocol).queryMobilePosition(anyString(), any());
        verify(protocol).queryPreset(anyString());
        verify(protocol).queryDeviceStatus(anyString());
        verify(protocol).reboot(anyString());
        verify(protocol).controlRecord(anyString(), eq(true));
        verify(protocol).controlRecord(anyString(), eq(false));
        verify(ptz).ptzControl(any());
        verify(protocol).queryAlarm(any());
        verify(protocol).controlAlarm(anyString(), any(), any());
        verify(protocol).queryRecord(any());
        verify(protocol).setDeviceConfig(any());
        verifyNoMoreInteractions(protocol, ptz);
    }

    void missingAlarmAndInvalidSubscriptionDoNotWrite() throws Exception {
        var rows = mock(AlarmService.class);
        when(rows.page(any(Page.class), any())).thenAnswer(c -> c.getArgument(0));
        var alarms = new AlarmManager();
        setField(alarms, "alarmService", rows);
        setField(alarms, "alarmAssembler", new AlarmAssembler());
        var controller = new AlarmController();
        setField(controller, "alarmManager", alarms);
        setField(controller, "alarmWebAssembler", new AlarmWebAssembler());
        var subscriptions = new DeviceSubscriptionController();
        var service = mock(DeviceSubscriptionService.class);
        setField(subscriptions, "subscriptionService", service);
        var api = new MockScenario(9147885, controller, subscriptions, new HealthCheckController(), new EnumController());
        for (int n = 2; n <= 8; n++) api.call(n);
        api.verify(6, 21);
        verify(rows, times(2)).getById(anyLong());
        verify(rows).page(any(Page.class), any());
        verifyNoMoreInteractions(rows);
        verifyNoInteractions(service);
    }
}
