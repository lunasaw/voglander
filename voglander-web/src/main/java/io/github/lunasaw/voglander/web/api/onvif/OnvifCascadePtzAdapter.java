package io.github.lunasaw.voglander.web.api.onvif;

import io.github.lunasaw.voglander.intergration.wrapper.gb28181.cascade.CascadeOnvifPtz;
import io.github.lunasaw.voglander.manager.domaon.dto.cascade.CascadeChannelDTO;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

@Component
@RequiredArgsConstructor
class OnvifCascadePtzAdapter implements CascadeOnvifPtz {
    private final OnvifRegistry devices;
    private final OnvifNetwork networks;
    private final OnvifSoap soap;
    private final OnvifCredentialBook credentials;
    private final OnvifPtz ptz;

    @Override public void execute(CascadeChannelDTO binding, Motion motion) {
        String id = binding.getLocalDeviceId();
        if (id == null || !id.matches("onvif-[0-9a-f-]{36}") || !id.equals(binding.getLocalChannelId()))
            throw new IllegalArgumentException("Not an enrolled ONVIF default channel");
        var camera = devices.get(id.substring("onvif-".length()));
        var device = networks.device(camera.address());
        var trusted = credentials.trust(camera);
        if (trusted == null || trusted.serial() == null || trusted.serial().isBlank())
            throw new IllegalStateException("ONVIF identity is not provisioned for cascade control");
        var rule = credentials.match(trusted, device).orElse(null);
        var auth = rule == null ? null : credentials.credentials(rule.id(), camera.node(), device, trusted.manufacturer());
        var info = soap.inspect(device, auth);
        if (!trusted.manufacturer().equals(OnvifCredentialPolicy.vendor(info.manufacturer()))
            || !trusted.serial().equals(info.serial() == null ? "" : info.serial().strip()))
            throw new IllegalStateException("ONVIF identity changed");
        String profile = info.profiles().stream().findFirst().orElseThrow().token();
        if (motion.stop()) {
            ptz.stop(camera.address(), profile, auth);
        } else {
            ptz.move(camera.address(), profile, auth, "continuous", motion.pan(), motion.tilt(), motion.zoom());
        }
    }
}
