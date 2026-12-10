package io.github.lunasaw.voglander.common.constant.device;

import java.util.List;

/** Exact reserved identities outside real GB administrative domains; never contacts transports. */
public final class StartupExampleIdentity {
    public static final List<String> GB_DEVICE_IDS =
        List.of("00000000001320009001", "00000000001320009002", "00000000001320009003");
    public static final String UPSTREAM_PLATFORM_ID = "00000000002000009001";

    private StartupExampleIdentity() {}

    public static boolean gbDevice(String id) {
        return id != null && GB_DEVICE_IDS.contains(id);
    }

    public static boolean upstreamPlatform(String id) {
        return UPSTREAM_PLATFORM_ID.equals(id);
    }
}
