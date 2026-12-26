package io.github.lunasaw.voglander.manager.event;

import com.alibaba.fastjson2.JSON;

import io.github.lunasaw.voglander.common.enums.DeviceAgreementEnum;
import io.github.lunasaw.voglander.manager.domaon.dto.DeviceDTO;

/** Keep live asset writes and checked reconciliation on the same identity algorithm. */
public final class EventAssetIdentity {

    private EventAssetIdentity() {}

    public static String channelFingerprint(String deviceId, String channelId) {
        return EventRegistrationIdentityManager.fingerprint(deviceId, channelId);
    }

    public static String protocol(Integer type) {
        DeviceAgreementEnum agreement = DeviceAgreementEnum.getByType(type);
        if (agreement == null) {
            return null;
        }
        return switch (agreement) {
            case GB28181_IPC, GB28181_NVR -> EventRegistrationIdentityManager.PROTOCOL_GB28181;
            case ONVIF_IPC -> EventRegistrationIdentityManager.PROTOCOL_ONVIF;
        };
    }

    public static String deviceFingerprint(String protocol, Integer type, String ip, Integer port,
                                           String serverIp, String extend) {
        if (EventRegistrationIdentityManager.PROTOCOL_ONVIF.equals(protocol)) {
            if (extend != null && !extend.isBlank()) {
                try {
                    var root = JSON.parseObject(extend);
                    var onvif = root == null ? null : root.getJSONObject("onvif");
                    if (onvif != null) {
                        String node = onvif.getString("mediaNodeId");
                        String serviceAddress = onvif.getString("serviceAddress");
                        if (node != null && serviceAddress != null) {
                            return EventRegistrationIdentityManager.fingerprint(
                                EventRegistrationIdentityManager.PROTOCOL_ONVIF, node, serviceAddress);
                        }
                    }
                } catch (RuntimeException ignored) {
                    // Fallback to standard host/port/serverIp fingerprint if ONVIF extend JSON is absent or malformed.
                }
            }
            return EventRegistrationIdentityManager.fingerprint(
                EventRegistrationIdentityManager.PROTOCOL_ONVIF,
                serverIp,
                ip,
                port == null ? null : String.valueOf(port)
            );
        }
        String password = null;
        String serialNumber = null;
        if (extend != null && !extend.isBlank()) {
            try {
                DeviceDTO.ExtendInfo info = JSON.parseObject(extend, DeviceDTO.ExtendInfo.class);
                if (info != null) {
                    password = info.getPassword();
                    serialNumber = info.getSerialNumber();
                }
            } catch (RuntimeException ignored) {
                // Non-standard JSON extend does not block device registration identity.
            }
        }
        return EventRegistrationIdentityManager.fingerprint(
            protocol,
            type == null ? null : String.valueOf(type),
            ip,
            port == null ? null : String.valueOf(port),
            serverIp,
            password,
            serialNumber
        );
    }
}
