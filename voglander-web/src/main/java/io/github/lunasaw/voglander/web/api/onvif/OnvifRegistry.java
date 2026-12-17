package io.github.lunasaw.voglander.web.api.onvif;

import java.util.List;

import org.springframework.dao.DataAccessException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.UncategorizedSQLException;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

import io.github.lunasaw.voglander.manager.manager.OnvifDeviceManager;
import io.github.lunasaw.voglander.manager.manager.OnvifDeviceManager.Registration;
import io.github.lunasaw.voglander.web.config.StartupOfflineDeviceExamples;
import io.github.lunasaw.voglander.web.config.StartupOfflineDeviceExamples.History;

@Component
class OnvifRegistry {
    private static final String DUPLICATE_MESSAGE = "该媒体节点已添加此设备";

    record Camera(String id, String name, String node, String address, Boolean startupExample,
                  String status, List<History> startupHistory) {
        Camera(String id, String name, String node, String address) {
            this(id, name, node, address, null, null, null);
        }

        boolean offlineExample() { return Boolean.TRUE.equals(startupExample); }
    }

    private final OnvifDeviceManager devices;

    OnvifRegistry(OnvifDeviceManager devices) {
        this.devices = devices;
    }

    Camera find(String node, String endpoint) {
        Registration registration = devices.find(node, endpoint);
        return registration == null ? null : camera(registration);
    }

    List<Camera> list() {
        return devices.list().stream().map(this::withStartupHistory).toList();
    }

    Camera get(String id) {
        Registration registration = devices.get(id);
        if (registration == null) throw missingCamera();
        return withStartupHistory(registration);
    }

    Camera cascadeCamera(String deviceId, String channelId) {
        Registration registration = devices.getCascadeRegistration(deviceId, channelId);
        if (registration == null) throw missingCamera();
        return withStartupHistory(registration);
    }

    private static Camera camera(Registration registration) {
        return new Camera(registration.id(), registration.name(), registration.node(), registration.address());
    }

    private Camera withStartupHistory(Registration registration) {
        Camera camera = camera(registration);
        if (!StartupOfflineDeviceExamples.reservedOnvifEndpoint(camera.id(), camera.address())) return camera;
        var history = StartupOfflineDeviceExamples.readHistory("onvif-" + camera.id(), devices.assetMetadata(camera.id()));
        return new Camera(camera.id(), camera.name(), camera.node(), camera.address(), true, "offline", history);
    }

    public Camera save(String id, String name, String node, String endpoint) {
        if (name == null || name.isBlank() || name.length() > 80) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "设备名称需在 1 到 80 字符之间");
        }
        try {
            return camera(devices.save(id, name.strip(), node, endpoint));
        } catch (OnvifDeviceManager.MissingCamera ex) {
            throw missingCamera();
        } catch (OnvifDeviceManager.MissingAsset ex) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "设备资产关联不存在，请检查数据");
        } catch (OnvifDeviceManager.DuplicateRegistration ex) {
            throw duplicate();
        } catch (DataIntegrityViolationException ex) {
            throw new RegistrationConstraint(ex);
        } catch (UncategorizedSQLException ex) {
            if ((ex.getSQLException().getErrorCode() & 0xff) == 19) throw new RegistrationConstraint(ex);
            throw ex;
        }
    }

    // Confirmation and scheduled enrollment still consume the legacy rejection.
    static final class RegistrationConstraint extends ResponseStatusException {
        private RegistrationConstraint(DataAccessException cause) {
            super(HttpStatus.CONFLICT, DUPLICATE_MESSAGE, cause);
        }
    }

    RuntimeException manualFailure(RegistrationConstraint constraint) {
        var failure = (DataAccessException) constraint.getCause();
        return devices.duplicateAfterRollback(failure) ? constraint : failure;
    }

    public void delete(String id) {
        try {
            devices.delete(id);
        } catch (OnvifDeviceManager.MissingCamera ex) {
            throw missingCamera();
        }
    }

    private static ResponseStatusException missingCamera() {
        return new ResponseStatusException(HttpStatus.NOT_FOUND, "ONVIF 设备不存在");
    }

    private static ResponseStatusException duplicate() {
        return new ResponseStatusException(HttpStatus.CONFLICT, DUPLICATE_MESSAGE);
    }
}
