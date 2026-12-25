package io.github.lunasaw.voglander.manager.manager;

import java.net.URI;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.util.StringUtils;

import com.alibaba.fastjson2.JSON;

import io.github.lunasaw.voglander.common.enums.DeviceAgreementEnum;
import io.github.lunasaw.voglander.manager.event.EventRegistrationIdentityManager;
import io.github.lunasaw.voglander.repository.device.DeviceRegistrationStore;
import io.github.lunasaw.voglander.repository.onvif.OnvifDeviceStore;
import io.github.lunasaw.voglander.repository.onvif.OnvifDeviceStore.RegistrationRow;

@Component
public class OnvifDeviceManager {
    private static final int ASSET_TYPE = DeviceAgreementEnum.ONVIF_IPC.getType();

    private final OnvifDeviceStore store;
    private final DeviceManager deviceManager;

    public OnvifDeviceManager(OnvifDeviceStore store, DeviceManager deviceManager) {
        this.store = store;
        this.deviceManager = deviceManager;
    }

    @Autowired
    private DeviceRegistrationStore associations;

    @Autowired(required = false)
    private EventRegistrationIdentityManager eventRegistrations;

    record CascadeTarget(Integer type, String cameraId, boolean conflict) {
        boolean registered() {
            return cameraId != null;
        }
    }

    CascadeTarget cascadeTarget(String deviceId, String channelId) {
        var association = associations.cascadeAssociation(deviceId, channelId);
        String registration = association.registration();
        String channelRegistration = association.channelRegistration();
        boolean registeredDevice = registration != null && assetDeviceId(registration).equals(deviceId);
        boolean registeredChannel = channelRegistration != null && assetDeviceId(channelRegistration).equals(channelId);
        boolean conflict = (StringUtils.hasText(deviceId) && association.foreignChannel())
            || (registeredDevice && (!Integer.valueOf(ASSET_TYPE).equals(association.deviceType())
                || !deviceId.equals(channelId)))
            || (registeredChannel && !registeredDevice)
            || (registration != null && !registeredDevice) || (channelRegistration != null && !registeredChannel);
        return new CascadeTarget(association.deviceType(), registeredDevice ? registration : null, conflict);
    }

    public Registration getCascadeRegistration(String deviceId, String channelId) {
        CascadeTarget target = cascadeTarget(deviceId, channelId);
        return target.registered() && !target.conflict() ? get(target.cameraId()) : null;
    }

    public record Registration(String id, String name, String node, String address) {}

    public Registration find(String node, String endpoint) {
        return toRegistration(store.find(node, endpoint));
    }

    public boolean duplicateAfterRollback(DataAccessException failure) {
        // A caller may have joined an outer transaction. Never read from its snapshot or borrow another connection.
        if (!(failure instanceof OnvifDeviceStore.EndpointRecheck pending)
            || TransactionSynchronizationManager.isActualTransactionActive()
            || TransactionSynchronizationManager.isSynchronizationActive()) return false;
        try {
            Registration owner = find(pending.node(), pending.endpoint());
            return owner != null && !pending.cameraId().equals(owner.id());
        } catch (RuntimeException readFailure) {
            pending.getCause().addSuppressed(readFailure);
            throw pending;
        }
    }

    public List<Registration> list() {
        return store.list().stream().map(OnvifDeviceManager::toRegistration).toList();
    }

    public Registration get(String id) {
        return toRegistration(store.get(id));
    }

    public String assetMetadata(String cameraId) {
        return store.assetMetadata(assetDeviceId(cameraId), ASSET_TYPE);
    }

    @Transactional(rollbackFor = Exception.class)
    public Registration save(String id, String label, String node, String endpoint) {
        URI address = URI.create(endpoint);
        int port = address.getPort() >= 0 ? address.getPort() : ("https".equals(address.getScheme()) ? 443 : 80);
        String extend = JSON.toJSONString(Map.of("onvif",
            Map.of("schemaVersion", 1, "serviceAddress", endpoint, "mediaNodeId", node)));

        Registration existing = find(node, endpoint);
        if (existing != null && !existing.id().equals(id)) {
            throw new DuplicateRegistration();
        }

        boolean creating = id == null;
        RegistrationRow previous = (!creating && hasConfiguredSite()) ? store.get(id) : null;
        String cameraId = creating ? UUID.randomUUID().toString() : id;
        String deviceId = assetDeviceId(cameraId);
        try {
            if (creating) {
                store.insertAsset(deviceId, ASSET_TYPE, label, address.getHost(), port, node, extend);
                store.insertRegistration(cameraId, label, node, endpoint);
            } else {
                if (store.updateRegistration(cameraId, label, node, endpoint) != 1) {
                    throw new MissingCamera();
                }
                if (store.updateAsset(deviceId, ASSET_TYPE, label, address.getHost(), port, node, extend) != 1) {
                    throw new MissingAsset();
                }
            }
        } catch (OnvifDeviceStore.EndpointConflict conflict) {
            throw new DuplicateRegistration(conflict);
        }

        if (hasConfiguredSite()) {
            boolean endpointOrNodeChanged = creating || previous == null
                || !Objects.equals(previous.serverId(), node)
                || !Objects.equals(previous.endpoint(), endpoint);
            if (endpointOrNodeChanged
                    || eventRegistrations.resolveCurrentEventSource(EventRegistrationIdentityManager.PROTOCOL_ONVIF, deviceId, null).isEmpty()) {
                eventRegistrations.syncDeviceRegistrationIfConfigured(
                    EventRegistrationIdentityManager.PROTOCOL_ONVIF,
                    deviceId,
                    EventRegistrationIdentityManager.fingerprint(EventRegistrationIdentityManager.PROTOCOL_ONVIF, node, endpoint),
                    null
                );
            }
        }

        Long assetId = store.findAssetId(deviceId, ASSET_TYPE);
        deviceManager.invalidateAfterCommit(assetId, creating ? null : deviceId, deviceId);
        return new Registration(cameraId, label, node, endpoint);
    }

    @Transactional(rollbackFor = Exception.class)
    public void delete(String id) {
        if (store.deleteRegistration(id) != 1) {
            throw new MissingCamera();
        }
        if (store.hasTrustTable()) {
            store.deleteTrust(id);
        }
        String deviceId = assetDeviceId(id);
        Long assetId = store.findAssetId(deviceId, ASSET_TYPE);
        if (store.deleteAsset(deviceId, ASSET_TYPE) > 0) {
            deviceManager.invalidateAfterCommit(assetId, deviceId, null);
        } else {
            deviceManager.invalidateMissingAssetAfterCommit(deviceId, ASSET_TYPE);
        }
        if (hasConfiguredSite()) {
            eventRegistrations.markDeviceDeletedIfConfigured(EventRegistrationIdentityManager.PROTOCOL_ONVIF, deviceId);
        }
    }

    private boolean hasConfiguredSite() {
        return eventRegistrations != null && eventRegistrations.currentSiteId().isPresent();
    }

    private static Registration toRegistration(RegistrationRow row) {
        return row == null ? null : new Registration(row.id(), row.label(), row.serverId(), row.endpoint());
    }

    static String assetDeviceId(String cameraId) {
        return "onvif-" + cameraId;
    }

    public static class DuplicateRegistration extends RuntimeException {
        public DuplicateRegistration() {}

        private DuplicateRegistration(Throwable cause) {
            super(cause);
        }
    }

    public static class MissingCamera extends RuntimeException {}

    public static class MissingAsset extends RuntimeException {}
}
