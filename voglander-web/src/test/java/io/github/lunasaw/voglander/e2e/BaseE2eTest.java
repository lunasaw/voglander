package io.github.lunasaw.voglander.e2e;

import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

import io.github.lunasaw.sip.common.entity.Device;
import io.github.lunasaw.sip.common.entity.ToDevice;
import io.github.lunasaw.voglander.config.CacheTestConfig;
import io.github.lunasaw.voglander.config.TestRedisConfig;
import io.github.lunasaw.voglander.intergration.wrapper.gb28181.config.properties.VoglanderSipClientProperties;
import io.github.lunasaw.voglander.intergration.wrapper.gb28181.config.properties.VoglanderSipServerProperties;
import io.github.lunasaw.voglander.intergration.wrapper.gb28181.supplier.VoglanderClientDeviceSupplier;
import io.github.lunasaw.voglander.manager.event.ShardDispatcher;
import io.github.lunasaw.voglander.web.ApplicationWeb;

/**
 * E2E 测试基类：统一所有真实 SIP 协议栈端到端用例的 Spring 上下文，消除上下文碎片化。
 * <p>
 * {@code SipLayer} 的协议栈、监听点和事件分发器为 JVM 级共享资源。全量回归由
 * {@code backend-regression} 把这些用例放在独立的 Surefire 进程中，避免其他测试
 * 上下文替换监听器，导致已注册设备的目录和设备信息回调丢失。
 * <p>
 * 解决：所有 E2E 类共享本基类完全一致的上下文配置(含同一个 {@code @MockitoSpyBean} 覆盖),
 * Spring TestContext 据此命中同一缓存键 → 全程唯一上下文、唯一监听器、端口只绑一次、路由稳定。
 * spy 默认委派真实 {@code ShardDispatcher}，故未显式打桩的测试类仍走真实分发与落库；
 * Mockito 在每个测试方法后自动重置 spy。需要拦截事件的类(Alarm/MediaInvite/Playback/VoiceBroadcast)
 * 直接复用继承来的 {@link #shardSpy} 字段进行 {@code doAnswer}/验证。仅改测试、不动生产启动代码。
 * <p>
 * 注意：HTTP 服务使用 RANDOM_PORT 避免并发测试端口冲突，SIP 端口（5060/5061）由 SIP 协议栈管理。
 * Redis 使用 {@link TestRedisConfig} 提供的 mock beans，缓存使用 {@link CacheTestConfig} 提供的动态缓存管理器，
 * 自环 SIP 401 重发目标解析仅由测试内嵌 {@link LoopbackSipClientTestConfig} 提供。
 */
@SpringBootTest(classes = ApplicationWeb.class, webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
@Import({TestRedisConfig.class, CacheTestConfig.class, BaseE2eTest.LoopbackSipClientTestConfig.class})
@TestPropertySource(properties = {
    "sse.type=local",
    "voglander.business-settings.sip-file=",
    // Keep the protocol E2E context self-contained. Do not rely on profile
    // resource ordering for the process-wide SIP listener properties.
    "sip.enable=true",
    "sip.enable-log=true",
    "sip.server.enabled=true",
    "sip.server.ip=127.0.0.1",
    "sip.server.listen-ip=127.0.0.1",
    "sip.server.port=5060",
    "sip.server.domain=34020000002000000001",
    "sip.server.server-id=34020000002000000001",
    "sip.server.server-name=GB28181-Server",
    "sip.server.enable-udp=true",
    "sip.server.enable-tcp=true",
    "sip.client.enabled=true",
    "sip.client.client-id=34020000001320000001",
    "sip.client.client-name=GB28181-Client",
    "sip.client.domain=127.0.0.1",
    "sip.client.listen-ip=127.0.0.1",
    "sip.client.port=5061",
    "sip.client.realm=34020000",
    "sip.client.password=123456",
    "sip.client.transport=UDP"
})
public abstract class BaseE2eTest {

    /**
     * 随机分配的 HTTP 服务器端口，避免并发测试时端口冲突
     * SIP 端口（5060/5061）由 SIP 协议栈统一管理
     */
    @LocalServerPort
    protected int port;

    /**
     * 全 E2E 共享的 ShardDispatcher spy。声明在基类以保证 各测试类的上下文覆盖元数据完全一致，
     * 从而命中同一个上下文缓存键(单一上下文、单一 SIP 监听器、路由确定)。
     * 默认委派真实实现，需要拦截事件链路的子类可直接对其 {@code doAnswer}。
     */
    @MockitoSpyBean
    protected ShardDispatcher shardSpy;

    /**
     * 仅限 SIP 自环 E2E 测试的客户端目标解析：当测试客户端（5061）向本进程服务端（5060）
     * 发送 REGISTER 收到 401 质询时，按测试配置的本地 serverId 构造回环 {@link ToDevice} 完成重发，
     * 保持生产 {@link VoglanderClientDeviceSupplier} 不包含任何自环/实验分支。
     */
    @TestConfiguration
    static class LoopbackSipClientTestConfig {

        @Bean("voglanderClientDeviceSupplier")
        @Primary
        VoglanderClientDeviceSupplier voglanderClientDeviceSupplier(
            VoglanderSipServerProperties serverProperties,
            VoglanderSipClientProperties clientProperties) {
            return new VoglanderClientDeviceSupplier() {
                @Override
                public Device getDevice(String deviceId) {
                    Device resolved = super.getDevice(deviceId);
                    return resolved != null ? resolved : buildLoopbackServer(deviceId);
                }

                @Override
                public ToDevice getToDevice(String deviceId) {
                    ToDevice resolved = super.getToDevice(deviceId);
                    return resolved != null ? resolved : buildLoopbackServer(deviceId);
                }

                private ToDevice buildLoopbackServer(String deviceId) {
                    if (deviceId == null || serverProperties == null
                        || !deviceId.equals(serverProperties.getServerId())) {
                        return null;
                    }
                    String host = serverProperties.getIp() != null ? serverProperties.getIp() : "127.0.0.1";
                    String domain = serverProperties.getDomain();
                    String realm = domain != null && domain.length() >= 10 ? domain.substring(0, 10) : "3402000000";
                    String transport = clientProperties != null ? clientProperties.getTransport() : null;
                    ToDevice toDevice = new ToDevice();
                    toDevice.setUserId(serverProperties.getServerId());
                    toDevice.setIp(host);
                    toDevice.setPort(serverProperties.getPort());
                    toDevice.setHostAddress(host + ":" + serverProperties.getPort());
                    toDevice.setRealm(realm);
                    toDevice.setTransport("TCP".equalsIgnoreCase(transport) ? "TCP" : "UDP");
                    toDevice.setCharset("UTF-8");
                    toDevice.setPassword(clientProperties != null ? clientProperties.getPassword() : null);
                    return toDevice;
                }
            };
        }
    }
}
