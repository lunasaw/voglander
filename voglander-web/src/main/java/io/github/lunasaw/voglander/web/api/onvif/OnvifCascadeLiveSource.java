package io.github.lunasaw.voglander.web.api.onvif;

import io.github.lunasaw.voglander.common.enums.DeviceAgreementEnum;
import io.github.lunasaw.voglander.intergration.wrapper.gb28181.cascade.CascadeLiveSource;
import io.github.lunasaw.voglander.manager.manager.OnvifCredentialPolicy;
import io.github.lunasaw.voglander.manager.domaon.dto.cascade.CascadeChannelDTO;
import java.net.URI;
import java.time.Duration;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

/** Reuses the enrolled camera, stored ONVIF trust policy and the media node that actually owns the stream. */
@Component
@RequiredArgsConstructor
class OnvifCascadeLiveSource implements CascadeLiveSource {
    private final OnvifRegistry devices;
    private final OnvifNetwork networks;
    private final OnvifMedia media;
    private final OnvifSoap soap;
    private final OnvifCredentialBook credentials;

    @Override public boolean supports(Integer deviceType) {
        return Integer.valueOf(DeviceAgreementEnum.ONVIF_IPC.getType()).equals(deviceType);
    }

    record CameraInput(OnvifRegistry.Camera camera, URI stream, OnvifSoap.Credentials auth) {
        @Override public String toString() { return "ONVIF camera input"; }
    }

    CameraInput resolve(CascadeChannelDTO channel) {
        var camera = devices.cascadeCamera(channel.getLocalDeviceId(), channel.getLocalChannelId());
        URI endpoint = networks.device(camera.address());
        var trusted = credentials.trust(camera);
        var rule = credentials.match(trusted, endpoint).orElse(null);
        var auth = rule == null ? null : credentials.credentials(rule.id(), camera.node(), endpoint, trusted.manufacturer());
        var info = soap.inspect(endpoint, auth);
        if (auth != null && (!trusted.manufacturer().equals(OnvifCredentialPolicy.vendor(info.manufacturer()))
            || !trusted.serial().equals(info.serial() == null ? "" : info.serial().strip()))) {
            throw new IllegalStateException("ONVIF identity changed");
        }
        var profile = info.profiles().stream().findFirst().orElseThrow();
        return new CameraInput(camera, soap.stream(endpoint, profile.token(), auth), auth);
    }

    @Override public Stream acquire(CascadeChannelDTO channel) {
        var input = resolve(channel);
        var camera = input.camera();
        String owner = "cascade:" + UUID.randomUUID();
        var preview = media.startCascade(camera, input.stream(), input.auth(), owner);
        Runnable release = () -> media.stop(camera.id(), preview.stream(), owner);
        var node = media.pinnedPreviewNode(preview.stream());
        try {
            long deadline = System.nanoTime() + Duration.ofSeconds(6).toNanos();
            while (System.nanoTime() < deadline) {
                if (media.sourceOnline(node, preview.app(), preview.stream())) {
                    return new Stream(node.getHost(), node.getSecret(), preview.vhost(), preview.app(), preview.stream(), release);
                }
                Thread.sleep(120);
            }
            throw new IllegalStateException("ONVIF source did not become ready");
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            release.run();
            throw new IllegalStateException("Cascade acquisition interrupted", ex);
        } catch (RuntimeException ex) {
            release.run();
            throw ex;
        }
    }
}
