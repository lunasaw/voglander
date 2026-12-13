package io.github.lunasaw.voglander.e2e;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationEvent;
import org.springframework.context.ApplicationListener;
import org.springframework.context.ConfigurableApplicationContext;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;

import io.github.lunasaw.gbproxy.client.eventbus.event.ClientRegisterChallengeEvent;
import io.github.lunasaw.gbproxy.client.transmit.cmd.ClientCommandSender;
import io.github.lunasaw.gbproxy.server.api.dto.LifecycleType;
import io.github.lunasaw.gbproxy.server.transmit.event.ServerLifecycleEvent;
import io.github.lunasaw.sip.common.entity.FromDevice;
import io.github.lunasaw.sip.common.entity.ToDevice;
import io.github.lunasaw.voglander.repository.entity.DeviceDO;
import io.github.lunasaw.voglander.repository.mapper.DeviceMapper;
import lombok.extern.slf4j.Slf4j;

/**
 * TC-SIP-01/02/03：真实 SIP 协议栈端到端注册测试。
 * <p>
 * 链路：{@code ClientCommandSender.sendRegisterCommand} → SIP/UDP → Server(5060)
 * → {@code VoglanderBusinessNotifier}(@Async) → {@code ShardDispatcher}
 * → {@code Gb28181ProtocolHandler} → {@code DeviceRegisterService.login} → SQLite
 * </p>
 * 不加 {@code @Transactional}：异步链路在独立线程写 DB，由 {@code @AfterEach} 手动清理。
 */
@Slf4j
class SipRegistrationE2eTest extends BaseE2eTest {

    // 必须与 VoglanderSipClientProperties 默认绑定一致：
    // 上下文复用时 @TestPropertySource 无法重新初始化已绑定的 SIP 协议栈
    private static final String CLIENT_ID  = "34020000001320000001";
    private static final String SERVER_ID  = "34020000002000000001";
    private static final String PASSWORD   = "123456";

    @Autowired private DeviceMapper deviceMapper;
    @Autowired private ConfigurableApplicationContext application;

    @AfterEach
    void cleanup() {
        deviceMapper.delete(Wrappers.<DeviceDO>lambdaQuery().eq(DeviceDO::getDeviceId, CLIENT_ID));
    }

    private FromDevice from() {
        return FromDevice.getInstance(CLIENT_ID, "127.0.0.1", 5061);
    }

    private ToDevice to() {
        ToDevice to = ToDevice.getInstance(SERVER_ID, "127.0.0.1", 5060);
        to.setPassword(PASSWORD);
        return to;
    }

    @Test
    @DisplayName("TC-SIP-01 真实 SIP REGISTER → 401 → Digest → 200 OK → DB 在线")
    void fullSipRegister_shouldPersistOnlineDevice() {
        ClientCommandSender.sendRegisterCommand(from(), to(), 3600);

        await().atMost(20, SECONDS).untilAsserted(() -> {
            DeviceDO d = deviceMapper.selectOne(
                Wrappers.<DeviceDO>lambdaQuery().eq(DeviceDO::getDeviceId, CLIENT_ID));
            assertThat(d).as("设备记录应已写入 tb_device").isNotNull();
            assertThat(d.getStatus()).as("状态应为在线(1)").isEqualTo(1);
            assertThat(d.getIp()).as("IP 应为 127.0.0.1").isEqualTo("127.0.0.1");
        });
        log.info("✅ TC-SIP-01 通过");
    }

    @Test
    @DisplayName("TC-SIP-02 真实 SIP REGISTER(expires=0) → 设备状态下线(0)")
    void fullSipUnregister_shouldSetDeviceOffline() {
        ClientCommandSender.sendRegisterCommand(from(), to(), 3600);
        await().atMost(20, SECONDS).until(() ->
            deviceMapper.selectOne(Wrappers.<DeviceDO>lambdaQuery()
                .eq(DeviceDO::getDeviceId, CLIENT_ID)) != null);

        ClientCommandSender.sendUnregisterCommand(from(), to());

        await().atMost(20, SECONDS).untilAsserted(() -> {
            DeviceDO d = deviceMapper.selectOne(
                Wrappers.<DeviceDO>lambdaQuery().eq(DeviceDO::getDeviceId, CLIENT_ID));
            assertThat(d).isNotNull();
            assertThat(d.getStatus()).as("注销后状态应为离线(0)").isEqualTo(0);
        });
        log.info("✅ TC-SIP-02 通过");
    }

    @Test
    @DisplayName("两次注销均需通过原 Call-ID 的 401 挑战并下线同一行，重新注册不影响其他设备")
    void unregisterTwiceThenRegisterAgain() {
        DeviceDO peer = new DeviceDO();
        peer.setDeviceId("34020000001320000987");
        peer.setStatus(1);
        peer.setIp("127.0.0.1");
        peer.setPort(5082);
        peer.setServerIp("127.0.0.1");
        deviceMapper.insert(peer);

        Set<String> challenges = ConcurrentHashMap.newKeySet();
        Map<String, Integer> offline = new ConcurrentHashMap<>();
        ApplicationListener<ApplicationEvent> observer = event -> {
            if (event instanceof ClientRegisterChallengeEvent challenge) {
                challenges.add(challenge.getCallId());
            }
            if (event instanceof ServerLifecycleEvent lifecycle && CLIENT_ID.equals(lifecycle.getDeviceId())
                    && lifecycle.getType() == LifecycleType.OFFLINE) {
                offline.put(lifecycle.getSipTransaction().getCallId(), lifecycle.getRegisterInfo().getExpire());
            }
        };
        application.addApplicationListener(observer);
        try {
            ClientCommandSender.sendRegisterCommand(from(), to(), 3600);
            await().atMost(20, SECONDS).untilAsserted(() -> assertThat(registeredDevice().getStatus()).isEqualTo(1));
            Long id = registeredDevice().getId();
            for (int attempt = 0; attempt < 2; attempt++) {
                String callId = ClientCommandSender.sendUnregisterCommand(from(), to());
                await().atMost(20, SECONDS).untilAsserted(() -> {
                    assertThat(challenges).contains(callId);
                    assertThat(offline).containsEntry(callId, 0);
                    DeviceDO current = registeredDevice();
                    assertThat(current.getId()).isEqualTo(id);
                    assertThat(current.getStatus()).isZero();
                    assertThat(deviceMapper.selectById(peer.getId()).getStatus()).isEqualTo(1);
                });
            }
            assertThat(offline).hasSize(2);
            ClientCommandSender.sendRegisterCommand(from(), to(), 3600);
            await().atMost(20, SECONDS).untilAsserted(() -> {
                DeviceDO current = registeredDevice();
                assertThat(current.getId()).isEqualTo(id);
                assertThat(current.getStatus()).isEqualTo(1);
                assertThat(deviceMapper.selectById(peer.getId()).getStatus()).isEqualTo(1);
            });
        } finally {
            application.removeApplicationListener(observer);
            deviceMapper.deleteById(peer.getId());
        }
    }

    private DeviceDO registeredDevice() {
        DeviceDO device = deviceMapper.selectOne(Wrappers.<DeviceDO>lambdaQuery()
            .eq(DeviceDO::getDeviceId, CLIENT_ID));
        assertThat(device).isNotNull();
        return device;
    }

    @Test
    @DisplayName("TC-SIP-03 重复 REGISTER 幂等：不产生重复记录")
    void duplicateRegister_shouldNotCreateDuplicateRecord() throws InterruptedException {
        ClientCommandSender.sendRegisterCommand(from(), to(), 3600);
        await().atMost(20, SECONDS).until(() ->
            deviceMapper.selectOne(Wrappers.<DeviceDO>lambdaQuery()
                .eq(DeviceDO::getDeviceId, CLIENT_ID)) != null);

        Long firstId = deviceMapper.selectOne(
            Wrappers.<DeviceDO>lambdaQuery().eq(DeviceDO::getDeviceId, CLIENT_ID)).getId();

        ClientCommandSender.sendRegisterCommand(from(), to(), 3600);
        Thread.sleep(2000);

        List<DeviceDO> records = deviceMapper.selectList(
            Wrappers.<DeviceDO>lambdaQuery().eq(DeviceDO::getDeviceId, CLIENT_ID));
        assertThat(records).as("重复注册不应产生多条记录").hasSize(1);
        assertThat(records.get(0).getId()).as("upsert 应复用同一行").isEqualTo(firstId);
        log.info("✅ TC-SIP-03 通过");
    }
}
