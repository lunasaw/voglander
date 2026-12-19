package io.github.lunasaw.voglander.e2e;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;

import io.github.lunasaw.gb28181.common.entity.control.instruction.PTZInstructionFormat;
import io.github.lunasaw.gb28181.common.entity.control.instruction.enums.PTZControlEnum;
import io.github.lunasaw.gbproxy.client.transmit.cmd.ClientCommandSender;
import io.github.lunasaw.sip.common.entity.FromDevice;
import io.github.lunasaw.sip.common.entity.ToDevice;
import io.github.lunasaw.voglander.client.domain.device.qo.DevicePtzReq;
import io.github.lunasaw.voglander.config.MockDeviceAdapter;
import io.github.lunasaw.voglander.intergration.wrapper.gb28181.supplier.VoglanderServerDeviceSupplier;
import io.github.lunasaw.voglander.manager.manager.DeviceManager;
import io.github.lunasaw.voglander.repository.entity.DeviceChannelDO;
import io.github.lunasaw.voglander.repository.mapper.DeviceChannelMapper;
import io.github.lunasaw.voglander.service.command.impl.GbDeviceCommandService;

/**
 * TC-PTZ-01/02：设备 PTZ 控制端到端测试（真实 SIP 协议栈）。
 * 链路：GbDeviceCommandService.ptzControl → ServerCommandSender → SIP/UDP → MockDeviceAdapter.onPtzControl
 */
class DeviceControlE2eTest extends BaseE2eTest {

    // Digest 重发使用配置中的 clientId，必须与回环设备一致。
    private static final String CLIENT_ID = "34020000001320000001";
    private static final String SERVER_ID = "34020000002000000001";
    private static final String PASSWORD  = "123456";

    @Autowired private GbDeviceCommandService commandService;
    @Autowired private DeviceManager deviceManager;
    @Autowired private DeviceChannelMapper channelMapper;
    @Autowired private VoglanderServerDeviceSupplier serverSupplier;
    @Autowired private MockDeviceAdapter mockDevice;

    @BeforeEach
    void register() {
        assertThat(deviceManager.getByDeviceId(CLIENT_ID)).as("注册前不应有旧设备").isNull();
        assertThat(ClientCommandSender.sendRegisterCommand(from(), to(), 3600)).as("REGISTER Call-ID").isNotBlank();
        await().atMost(5, SECONDS).untilAsserted(() -> {
            var device = deviceManager.getByDeviceId(CLIENT_ID);
            assertThat(device).isNotNull();
            assertThat(device.getStatus()).isEqualTo(1);
            assertThat(device.getPort()).isEqualTo(5061);
            assertThat(device.getExtendInfo().getTransport()).isEqualTo("UDP");
        });

        // 等回查落库后再核对发送端实际使用的目标，不能靠改写设备记录让路由看起来正确。
        await().atMost(3, SECONDS).untilAsserted(() -> {
            var device = deviceManager.getByDeviceId(CLIENT_ID);
            assertThat(device.getExtendInfo().getDeviceInfo()).contains(MockDeviceAdapter.MOCK_DEVICE_NAME);
            assertThat(channelMapper.selectCount(mockChannel())).isOne();
            assertThat(deviceManager.getDtoByDeviceId(CLIENT_ID).getId()).isEqualTo(device.getId());
            ToDevice target = serverSupplier.getToDevice(CLIENT_ID);
            assertThat(target.getUserId()).isEqualTo(CLIENT_ID);
            assertThat(target.getIp()).isEqualTo("127.0.0.1");
            assertThat(target.getPort()).isEqualTo(5061);
            assertThat(target.getTransport()).isEqualTo("UDP");
        });
    }

    @AfterEach
    void cleanup() {
        channelMapper.delete(mockChannel());
        deviceManager.deleteDevice(CLIENT_ID);
        mockDevice.drainPtzQueue();
    }

    private LambdaQueryWrapper<DeviceChannelDO> mockChannel() {
        return Wrappers.<DeviceChannelDO>lambdaQuery()
            .eq(DeviceChannelDO::getDeviceId, CLIENT_ID)
            .eq(DeviceChannelDO::getChannelId, MockDeviceAdapter.MOCK_CHANNEL_ID);
    }

    @Test
    @DisplayName("TC-PTZ-01 服务端发 PTZ UP → MockDevice 收到 PTZ 上移命令")
    void ptzControl_up_receivedByDevice() throws InterruptedException {
        assertControl(PTZControlEnum.TILT_UP, 100);
    }

    @Test
    @DisplayName("TC-PTZ-02 服务端发 PTZ STOP → MockDevice 收到 PTZ 停止命令")
    void ptzControl_stop_receivedByDevice() throws InterruptedException {
        assertControl(PTZControlEnum.STOP, 128);
    }

    private void assertControl(PTZControlEnum control, int speed) throws InterruptedException {
        mockDevice.drainPtzQueue();
        DevicePtzReq req = new DevicePtzReq();
        req.setDeviceId(CLIENT_ID);
        req.setControl(control.name());
        req.setSpeed(speed);
        assertThat(commandService.ptzControl(req).isSuccess()).as("发送 PTZ %s", control).isTrue();

        var received = mockDevice.pollPtz(5, SECONDS);
        assertThat(received).as("模拟设备应收到 PTZ %s", control).isNotNull();
        assertThat(received.getDeviceId()).isEqualTo(CLIENT_ID);
        var instruction = PTZInstructionFormat.fromHexString(received.getPtzCmd());
        assertThat(instruction.isValid()).as("PTZ 指令头和校验码").isTrue();
        assertThat(instruction.getInstructionCode()).isEqualTo(control.getInstructionCode());
    }

    private FromDevice from() { return FromDevice.getInstance(CLIENT_ID, "127.0.0.1", 5061); }

    private ToDevice to() {
        ToDevice t = ToDevice.getInstance(SERVER_ID, "127.0.0.1", 5060);
        t.setPassword(PASSWORD);
        return t;
    }
}
