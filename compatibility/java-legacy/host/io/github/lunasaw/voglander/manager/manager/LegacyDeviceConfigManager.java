package io.github.lunasaw.voglander.manager.manager;

import io.github.lunasaw.voglander.compat.LegacyScope;
import io.github.lunasaw.voglander.repository.entity.DeviceConfigDO;

/** Explicit client API. The host supplies the current application bean. */
public abstract class LegacyDeviceConfigManager {
    private final DeviceConfigManager target;

    protected LegacyDeviceConfigManager(Class<?> owner) {
        target = LegacyScope.bindings(owner).config();
    }

    public DeviceConfigDO getByKey(String deviceId, String key) {
        return target.getByKey(deviceId, key);
    }

    public String getByValue(String deviceId, String key, String fallback) {
        return target.getByValue(deviceId, key, fallback);
    }

    public String getSystemValue(String key) {
        return target.getSystemValue(key);
    }

    public String getSystemValueWithDefault(String key, String key2) {
        return target.getSystemValueWithDefault(key, key2);
    }
}
