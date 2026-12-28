package io.github.lunasaw.voglander.intergration.wrapper.gb28181.supplier;

import javax.sip.RequestEvent;

import gov.nist.javax.sip.message.SIPRequest;
import lombok.AllArgsConstructor;
import lombok.NoArgsConstructor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Primary;
import org.springframework.stereotype.Component;

import io.github.lunasaw.gb28181.common.entity.enums.StreamModeEnum;
import io.github.lunasaw.sip.common.entity.Device;
import io.github.lunasaw.sip.common.entity.FromDevice;
import io.github.lunasaw.sip.common.entity.ToDevice;
import io.github.lunasaw.sip.common.service.ClientDeviceSupplier;
import io.github.lunasaw.sip.common.utils.SipUtils;
import io.github.lunasaw.voglander.intergration.wrapper.gb28181.cascade.CascadeDeviceSupplier;
import io.github.lunasaw.voglander.intergration.wrapper.gb28181.cascade.CascadeInviteAuthorization;
import io.github.lunasaw.voglander.intergration.wrapper.gb28181.config.properties.VoglanderSipClientProperties;
import io.github.lunasaw.voglander.manager.domaon.dto.DeviceDTO;
import io.github.lunasaw.voglander.manager.domaon.dto.cascade.CascadePlatformDTO;
import io.github.lunasaw.voglander.manager.manager.CascadePlatformManager;
import io.github.lunasaw.voglander.manager.manager.DeviceManager;
import lombok.extern.slf4j.Slf4j;

/**
 * Voglander客户端设备供应器
 * 与数据库集成的ClientDeviceSupplier实现
 * 
 * @author luna
 * @since 2025/8/2
 */
@Slf4j
@Component
@Primary
@NoArgsConstructor
@AllArgsConstructor
public class VoglanderClientDeviceSupplier implements ClientDeviceSupplier {

    @Autowired
    private DeviceManager                deviceManager;

    @Autowired
    private VoglanderSipClientProperties clientProperties;

    @Autowired(required = false)
    private CascadePlatformManager       cascadePlatformManager;

    @Autowired
    private CascadeInviteAuthorization cascadeInvites;

    @Autowired
    private CascadeDeviceSupplier cascadeDevices;

    private FromDevice                   clientFromDevice;

    @Override
    public FromDevice getClientFromDevice() {
        String effectiveClientId = clientProperties != null ? clientProperties.getClientId() : null;
        String effectivePassword = clientProperties != null ? clientProperties.getPassword() : null;

        if (clientFromDevice != null && effectiveClientId != null && !clientFromDevice.getUserId().equals(effectiveClientId)) {
            clientFromDevice = null;
        }

        if (clientFromDevice != null) {
            clientFromDevice.setPassword(effectivePassword);
            return clientFromDevice;
        }

        if (clientProperties == null) {
            log.error("VoglanderSipClientProperties未注入，无法创建客户端设备");
            return null;
        }

        clientFromDevice = new FromDevice();
        clientFromDevice.setUserId(effectiveClientId);

        String ip = clientProperties.getDomain();
        if (ip == null || ip.trim().isEmpty()) {
            ip = "127.0.0.1";
            log.warn("SIP客户端IP为空，使用默认值: {}", ip);
        }
        clientFromDevice.setIp(ip);

        int port = clientProperties.getPort();
        if (port <= 0 || port > 65535) {
            port = 5061;
            log.warn("SIP客户端端口无效，使用默认值: {}", port);
        }
        clientFromDevice.setPort(port);

        clientFromDevice.setRealm(clientProperties.getRealm());
        clientFromDevice.setPassword(effectivePassword);

        log.info("创建客户端FromDevice: deviceId={}, ip={}, port={}, realm={}",
            effectiveClientId, ip, port, clientProperties.getRealm());
        return clientFromDevice;
    }

    @Override
    public FromDevice getClientFromDevice(String sipId) {
        var upper = cascadePlatformManager == null || sipId == null ? null : cascadePlatformManager.getByPlatformId(sipId);
        if (upper == null) return getClientFromDevice();
        return CascadePlatformManager.isActiveUpper(upper) ? cascadeDevices.buildFromDevice(upper) : null;
    }

    @Override
    public boolean acceptsBye(RequestEvent event) {
        if (!(event.getRequest() instanceof SIPRequest request) || cascadeInvites == null
            || !cascadeInvites.knownUpper(request)) return false;
        // 上级可能在撤销通道共享之后才发 BYE。允许释放已建立的会话，不再授予点播权限。
        var dialog = event.getDialog();
        return dialog != null && dialog.getCallId() != null && request.getCallId() != null
            && request.getTo() != null && request.getFrom() != null
            && dialog.getCallId().getCallId().equals(request.getCallId().getCallId())
            && dialog.getLocalTag() != null && dialog.getLocalTag().equals(request.getTo().getTag())
            && dialog.getRemoteTag() != null && dialog.getRemoteTag().equals(request.getFrom().getTag())
            && cascadeInvites.matchesDialogPeer(request);
    }

    @Override
    public void setClientFromDevice(FromDevice fromDevice) {
        this.clientFromDevice = fromDevice;
        log.debug("设置客户端FromDevice: {}", fromDevice);
    }

    @Override
    public boolean checkDevice(RequestEvent evt) {
        try {
            SIPRequest request = (SIPRequest)evt.getRequest();
            if (("MESSAGE".equals(request.getMethod()) || "SUBSCRIBE".equals(request.getMethod()))
                && cascadePlatformManager != null) {
                String sender = SipUtils.getUserIdFromFromHeader(request);
                var upper = cascadePlatformManager.getByPlatformId(sender);
                if (upper != null) return cascadeInvites.permitsMessage(request, upper);
            }
            String toUserId = SipUtils.getUserIdFromToHeader(request);
            FromDevice from = getClientFromDevice();
            String clientId = from != null ? from.getUserId() : null;

            if ("INVITE".equals(request.getMethod()) && cascadeInvites != null && cascadeInvites.knownUpper(request)) {
                // Let the listener send a normal non-success SIP response for an unmapped channel.
                return true;
            }

            if (clientId == null || toUserId == null) {
                return false;
            }
            return toUserId.equals(clientId);
        } catch (Exception e) {
            log.error("客户端设备校验失败", e);
            return false;
        }
    }

    @Override
    public Device getDevice(String deviceId) {
        try {
            DeviceDTO deviceDTO = deviceManager.getDtoByDeviceId(deviceId);
            if (deviceDTO == null) {
                ToDevice cascadePlatform = buildCascadePlatformDevice(deviceId);
                if (cascadePlatform != null) {
                    return cascadePlatform;
                }
                log.warn("设备不存在: {}", deviceId);
                return null;
            }
            return convertToSipDevice(deviceDTO);
        } catch (Exception e) {
            log.error("获取设备失败: {}", deviceId, e);
            return null;
        }
    }

    @Override
    public ToDevice getToDevice(String deviceId) {
        try {
            DeviceDTO deviceDTO = deviceManager.getDtoByDeviceId(deviceId);
            if (deviceDTO == null) {
                ToDevice cascadePlatform = buildCascadePlatformDevice(deviceId);
                if (cascadePlatform != null) {
                    return cascadePlatform;
                }
                log.warn("设备不存在: {}", deviceId);
                return null;
            }
            Device device = convertToSipDevice(deviceDTO);
            return getToDevice(device);
        } catch (Exception e) {
            log.error("获取目标设备失败: {}", deviceId, e);
            return createDefaultToDevice(deviceId);
        }
    }

    /**
     * 级联注册 401 重发兜底：框架响应处理器会按 REGISTER 响应 To 头（上级 platformId）
     * 重新向 ClientDeviceSupplier 查询目标设备。上级平台不在 tb_device 中，需从
     * tb_cascade_platform 构造 ToDevice，否则不会发送带 Authorization 的第二轮 REGISTER。
     */
    private ToDevice buildCascadePlatformDevice(String deviceId) {
        if (deviceId == null || cascadePlatformManager == null) {
            return null;
        }
        CascadePlatformDTO platform = cascadePlatformManager.getByPlatformId(deviceId);
        if (platform == null) {
            return null;
        }

        int port = platform.getPlatformPort() != null ? platform.getPlatformPort() : 5060;
        String ip = platform.getPlatformIp() != null ? platform.getPlatformIp() : "127.0.0.1";
        ToDevice toDevice = new ToDevice();
        toDevice.setUserId(platform.getPlatformId());
        toDevice.setIp(ip);
        toDevice.setPort(port);
        toDevice.setHostAddress(ip + ":" + port);
        toDevice.setRealm(platform.getPlatformDomain() != null ? platform.getPlatformDomain() : extractRealm(platform.getPlatformId()));
        toDevice.setTransport("TCP".equalsIgnoreCase(platform.getTransport()) ? "TCP" : "UDP");
        toDevice.setCharset(platform.getCharset() != null ? platform.getCharset() : "GB2312");
        toDevice.setPassword(platform.getPassword());
        log.info("级联上级平台目标解析: platformId={}, host={}:{}, transport={}",
            platform.getPlatformId(), ip, port, toDevice.getTransport());
        return toDevice;
    }

    /**
     * 将数据库设备对象转换为SIP设备对象
     */
    public Device convertToSipDevice(DeviceDTO deviceDTO) {
        Device device = new ToDevice();
        DeviceDTO.ExtendInfo extendInfo = deviceDTO.getExtendInfo();

        int port = deviceDTO.getPort() != null ? deviceDTO.getPort() : 5060;
        device.setUserId(deviceDTO.getDeviceId());
        device.setIp(deviceDTO.getIp());
        device.setPort(port);
        if (deviceDTO.getIp() != null) {
            device.setHostAddress(deviceDTO.getIp() + ":" + port);
        }
        device.setRealm(extractRealm(deviceDTO.getDeviceId()));

        String transport = extendInfo != null ? extendInfo.getTransport() : null;
        device.setTransport("TCP".equalsIgnoreCase(transport) ? "TCP" : "UDP");

        device.setCharset(extendInfo != null && extendInfo.getCharset() != null ? extendInfo.getCharset() : "UTF-8");
        device.setPassword(extendInfo != null ? extendInfo.getPassword() : null);

        String rawStreamMode = extendInfo != null ? extendInfo.getStreamMode() : null;
        String streamMode = rawStreamMode != null ? rawStreamMode.replace("_", "-") : StreamModeEnum.UDP.getType();
        device.setStreamMode(StreamModeEnum.isValid(streamMode) ? streamMode : StreamModeEnum.UDP.getType());

        return device;
    }

    /**
     * 创建默认的ToDevice对象
     */
    private ToDevice createDefaultToDevice(String deviceId) {
        ToDevice toDevice = new ToDevice();
        toDevice.setUserId(deviceId != null ? deviceId : "unknown");
        toDevice.setIp("127.0.0.1");
        toDevice.setPort(5060);
        toDevice.setRealm(extractRealm(deviceId));
        return toDevice;
    }

    /**
     * 从设备ID中提取realm
     */
    private String extractRealm(String deviceId) {
        if (deviceId != null && deviceId.length() >= 8) {
            return deviceId.substring(0, 8);
        }
        return "34020000";
    }
}
