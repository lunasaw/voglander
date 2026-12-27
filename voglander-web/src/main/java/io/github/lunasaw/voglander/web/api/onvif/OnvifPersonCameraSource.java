package io.github.lunasaw.voglander.web.api.onvif;

import io.github.lunasaw.voglander.manager.manager.OnvifCredentialPolicy;
import java.io.IOException;
import java.net.URI;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

import io.github.lunasaw.voglander.client.domain.image.MediaSnapshotCommand;
import io.github.lunasaw.voglander.client.domain.image.SnapshotContent;
import io.github.lunasaw.voglander.client.service.image.MediaSnapshotAdapter;
import io.github.lunasaw.voglander.service.vision.OnvifPersonSource;

/** An enrolled camera is resolved inside the ONVIF access boundary before invoking ZLM. */
@Component
@ConditionalOnProperty(prefix = "voglander.vision", name = {"enabled", "fixture-tasks-enabled", "onvif-person-enabled"},
    havingValue = "true")
class OnvifPersonCameraSource implements OnvifPersonSource {
    private final OnvifRegistry devices;
    private final OnvifNetwork networks;
    private final OnvifMedia media;
    private final OnvifSoap soap;
    private final OnvifCredentialBook credentials;
    private final MediaSnapshotAdapter snapshots;

    OnvifPersonCameraSource(OnvifRegistry devices, OnvifNetwork networks, OnvifMedia media, OnvifSoap soap,
        OnvifCredentialBook credentials, MediaSnapshotAdapter snapshots) {
        this.devices = devices;
        this.networks = networks;
        this.media = media;
        this.soap = soap;
        this.credentials = credentials;
        this.snapshots = snapshots;
    }

    @Override public void validate(String id) {
        var camera = devices.get(id);
        networks.device(camera.address());
        media.node(camera.node());
    }

    @Override public SnapshotContent capture(String id) throws IOException {
        var camera = devices.get(id);
        URI endpoint = networks.device(camera.address());
        media.node(camera.node());
        var trusted = credentials.trust(camera);
        var rule = credentials.match(trusted, endpoint).orElse(null);
        var auth = rule == null ? null : credentials.credentials(rule.id(), camera.node(), endpoint, trusted.manufacturer());
        var info = soap.inspect(endpoint, auth);
        if (auth != null && (!trusted.manufacturer().equals(OnvifCredentialPolicy.vendor(info.manufacturer()))
            || !trusted.serial().equals(info.serial() == null ? "" : info.serial().strip()))) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "ONVIF 设备身份发生变化，须重新确认");
        }
        var profile = info.profiles().stream().findFirst().orElseThrow(
            () -> new ResponseStatusException(HttpStatus.BAD_GATEWAY, "ONVIF 设备没有可用的媒体配置"));
        URI target = soap.stream(endpoint, profile.token(), auth);
        return snapshots.capture(new MediaSnapshotCommand(camera.node(), OnvifMedia.playbackUrl(target, auth), 5));
    }
}
