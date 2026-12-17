package io.github.lunasaw.voglander.compat;

import io.github.lunasaw.voglander.intergration.wrapper.gb28181.talk.GbTalkService;
import io.github.lunasaw.voglander.manager.manager.DeviceChannelManager;
import io.github.lunasaw.voglander.manager.manager.DeviceConfigManager;
import io.github.lunasaw.voglander.manager.manager.DeviceManager;
import io.github.lunasaw.voglander.manager.manager.MediaNodeManager;
import io.github.lunasaw.voglander.manager.manager.UserManager;
import io.github.lunasaw.voglander.web.api.device.DeviceController;
import io.github.lunasaw.voglander.web.api.device.map.DeviceMapController;
import io.github.lunasaw.voglander.web.api.medianode.MediaNodeController;
import java.net.MalformedURLException;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Path;
import java.util.Objects;
import java.util.Set;

/** One trusted application and one client generation. Never put the facade jar on the host classpath. */
public final class LegacyScope extends URLClassLoader {
    private static final Set<String> OWNERS = Set.of(
        GbTalkService.class.getName(),
        DeviceManager.class.getName(),
        MediaNodeManager.class.getName(),
        DeviceChannelManager.class.getName(),
        DeviceConfigManager.class.getName(),
        UserManager.class.getName(),
        DeviceController.class.getName(),
        MediaNodeController.class.getName(),
        DeviceMapController.class.getName());

    public record Bindings(
            DeviceManager devices,
            MediaNodeManager nodes,
            DeviceChannelManager channels,
            DeviceConfigManager config,
            UserManager users,
            DeviceController deviceWeb,
            MediaNodeController nodeWeb) {
        public Bindings {
            Objects.requireNonNull(devices);
            Objects.requireNonNull(nodes);
            Objects.requireNonNull(channels);
            Objects.requireNonNull(config);
            Objects.requireNonNull(users);
            Objects.requireNonNull(deviceWeb);
            Objects.requireNonNull(nodeWeb);
        }
    }

    private final Bindings bindings;

    public LegacyScope(Path facadeJar, Bindings bindings) throws MalformedURLException {
        super(new URL[] {facadeJar.toUri().toURL()}, LegacyScope.class.getClassLoader());
        this.bindings = Objects.requireNonNull(bindings);
    }

    public static Bindings bindings(Class<?> owner) {
        if (!(owner.getClassLoader() instanceof LegacyScope scope) || !OWNERS.contains(owner.getName())) {
            throw new IllegalStateException("The legacy facade requires its own LegacyScope");
        }
        return scope.bindings;
    }

    @Override
    protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
        if (!OWNERS.contains(name)) return super.loadClass(name, resolve);
        synchronized (getClassLoadingLock(name)) {
            Class<?> type = findLoadedClass(name);
            if (type == null) type = findClass(name);
            if (resolve) resolveClass(type);
            return type;
        }
    }
}
