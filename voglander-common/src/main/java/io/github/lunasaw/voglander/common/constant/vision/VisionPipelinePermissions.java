package io.github.lunasaw.voglander.common.constant.vision;

import java.util.List;

import io.github.lunasaw.voglander.common.constant.image.ImageConstant;

/** All three grants must still be active for the persisted user, without an HTTP session. */
public final class VisionPipelinePermissions {
    private VisionPipelinePermissions() { }

    public static final List<String> REQUIRED = List.of("Device:Device:Query", "Device:Cmd:Live",
        ImageConstant.PERMISSION_COLLECTION_CREATE);
}
