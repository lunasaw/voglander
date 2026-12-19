package io.github.lunasaw.voglander.e2e;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import java.time.LocalDateTime;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.beans.factory.annotation.Autowired;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.luna.common.text.RandomStrUtil;

import io.github.lunasaw.gb28181.common.entity.notify.DeviceAlarmNotify;
import io.github.lunasaw.gbproxy.client.transmit.cmd.ClientCommandSender;
import io.github.lunasaw.sip.common.entity.FromDevice;
import io.github.lunasaw.sip.common.entity.ToDevice;
import io.github.lunasaw.voglander.manager.manager.DeviceManager;
import io.github.lunasaw.voglander.repository.entity.AlarmDO;
import io.github.lunasaw.voglander.repository.entity.DeviceDO;
import io.github.lunasaw.voglander.repository.mapper.AlarmMapper;
import io.github.lunasaw.voglander.repository.mapper.DeviceMapper;

/**
 * TC-ALM-01/02：告警通知端到端测试（真实 SIP 协议栈）。
 * 链路：ClientCommandSender.sendAlarmNotify → SIP/UDP MESSAGE → Server(5060)
 *       → VoglanderBusinessNotifier → ShardDispatcher.dispatch → handleAlarm → SQLite
 * <p>
 * 使用专属 CLIENT_ID（不与其他 E2E 复用），@BeforeEach 直接写 DB 而非 SIP REGISTER：
 * 避免高并发套件下 JAIN-SIP 事务冲突("Transaction exists -- cannot send response statelessly")
 * 和 SIP retransmit 在整个超时窗口内污染其他测试的设备状态。
 * Alarm NOTIFY 本身仍走真实 SIP 协议栈验证链路。
 */
class AlarmE2eTest extends BaseE2eTest {

    private static final String CLIENT_ID = "34020000001320000201";
    private static final String SERVER_ID = "34020000002000000001";
    private static final String PASSWORD  = "123456";

    @Autowired private DeviceMapper deviceMapper;
    @Autowired private DeviceManager deviceManager;
    @Autowired private AlarmMapper alarmMapper;

    @BeforeEach
    void register() {
        // 直接写 DB，不走 SIP REGISTER：避免并发下 JAIN-SIP 事务冲突
        DeviceDO device = new DeviceDO();
        device.setDeviceId(CLIENT_ID);
        device.setStatus(1);
        device.setIp("127.0.0.1");
        device.setPort(5061);
        device.setServerIp("127.0.0.1");
        device.setType(1);
        device.setRegisterTime(LocalDateTime.now());
        device.setKeepaliveTime(LocalDateTime.now());
        assertThat(deviceMapper.insert(device)).isOne();
        assertThat(deviceManager.getByDeviceId(CLIENT_ID).getStatus()).isEqualTo(1);
        assertThat(alarmMapper.selectCount(deviceAlarms())).isZero();
    }

    @AfterEach
    void cleanup() {
        alarmMapper.delete(deviceAlarms());
        deviceManager.deleteDevice(CLIENT_ID);
    }

    private LambdaQueryWrapper<AlarmDO> deviceAlarms() {
        return Wrappers.<AlarmDO>lambdaQuery().eq(AlarmDO::getDeviceId, CLIENT_ID);
    }

    @Test
    @DisplayName("TC-ALM-01 真实 SIP Alarm NOTIFY → 分发并生成未确认告警")
    void alarmNotify_handlerInvoked() {
        sendAlarm(buildAlarm(1, "2"));
        assertThat(alarmMapper.selectOne(deviceAlarms()).getAckStatus()).isZero();
    }

    @Test
    @DisplayName("TC-ALM-02 真实 SIP Alarm NOTIFY → deviceId 正确传递")
    void alarmNotify_deviceIdPropagated() {
        sendAlarm(buildAlarm(2, "3"));
        assertThat(alarmMapper.selectOne(deviceAlarms()).getDeviceId()).isEqualTo(CLIENT_ID);
    }

    private void sendAlarm(DeviceAlarmNotify alarm) {
        assertThat(ClientCommandSender.sendAlarmNotify(from(), to(), alarm)).as("Alarm Call-ID").isNotBlank();

        // SDK 的 Notify.Alarm 不透传 SIP Call-ID。按 XML 的 SN 区分本次通知和旧消息。
        await().atMost(10, SECONDS).untilAsserted(() -> {
            Mockito.verify(shardSpy).dispatch(Mockito.argThat(event ->
                "gb28181.Notify.Alarm".equals(event.type()) && CLIENT_ID.equals(event.deviceId())
                    && alarm.getSn().equals(event.payload().get("sn"))
                    && alarm.getAlarmPriority().equals(event.payload().get("alarmPriority"))));
            assertThat(alarmMapper.selectCount(deviceAlarms())).isOne();
        });
    }

    private DeviceAlarmNotify buildAlarm(int type, String priority) {
        DeviceAlarmNotify notify = new DeviceAlarmNotify();
        notify.setDeviceId(CLIENT_ID);
        notify.setSn(RandomStrUtil.getValidationCode());
        notify.setAlarmMethod("1");
        notify.setAlarmPriority(priority);
        notify.setAlarmTime("2024-01-01T12:00:00");
        DeviceAlarmNotify.AlarmInfo info = new DeviceAlarmNotify.AlarmInfo();
        info.setAlarmType(String.valueOf(type));
        notify.setInfo(info);
        return notify;
    }

    private FromDevice from() { return FromDevice.getInstance(CLIENT_ID, "127.0.0.1", 5061); }

    private ToDevice to() {
        ToDevice t = ToDevice.getInstance(SERVER_ID, "127.0.0.1", 5060);
        t.setPassword(PASSWORD);
        return t;
    }
}
