package io.github.lunasaw.voglander.service.vision;

import java.io.IOException;
import io.github.lunasaw.voglander.client.domain.image.SnapshotContent;

/** Resolves an enrolled camera to one current frame. Does not accept URLs or credentials in task payloads. */
public interface OnvifPersonSource {
    void validate(String deviceId);
    SnapshotContent capture(String deviceId) throws IOException;
}
