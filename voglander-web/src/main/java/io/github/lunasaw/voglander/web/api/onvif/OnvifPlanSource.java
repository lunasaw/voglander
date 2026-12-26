package io.github.lunasaw.voglander.web.api.onvif;

import io.github.lunasaw.voglander.manager.manager.OnvifCredentialPolicy;
import io.github.lunasaw.voglander.service.recording.RecordingPlans;
import io.github.lunasaw.voglander.service.recording.RecordingPlans.Feed;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

/** Resolve the current trust and rule only inside the camera boundary. No URL or credential is persisted in a plan. */
@Component
@RequiredArgsConstructor
@ConditionalOnProperty(name = {"voglander.recording-plans.enabled", "voglander.task.runtime-enabled"}, havingValue = "true")
@ConditionalOnProperty(name = "voglander.task.enabled", havingValue = "true", matchIfMissing = true)
class OnvifPlanSource implements RecordingPlans.OnvifSource {
    private final OnvifRegistry registry;
    private final OnvifCredentialBook credentials;
    private final OnvifNetwork network;
    private final OnvifSoap soap;

    @Override public String check(String device, String profile) {
        return inspect(device, profile, false).node();
    }

    @Override public Feed connect(String device, String profile) {
        return inspect(device, profile, true);
    }

    private Feed inspect(String device, String profile, boolean connect) {
        try {
            var camera = registry.get(device);
            if (camera.offlineExample()) throw new RecordingPlans.Missing();
            var endpoint = network.device(camera.address());
            var trust = credentials.trust(camera);
            if (trust == null || trust.serial().isBlank() || trust.manufacturer().isBlank()) throw new RecordingPlans.Denied();
            var rule = credentials.match(trust, endpoint).orElseThrow(RecordingPlans.Denied::new);
            var auth = credentials.credentials(rule.id(), camera.node(), endpoint, trust.manufacturer());
            var info = soap.inspect(endpoint, auth);
            if (!trust.manufacturer().equals(OnvifCredentialPolicy.vendor(info.manufacturer()))
                || info.serial() == null || !trust.serial().equals(info.serial().strip())) throw new RecordingPlans.Denied();
            if (info.profiles().stream().noneMatch(row -> profile.equals(row.token()))) throw new RecordingPlans.Missing();
            return new Feed(camera.node(), connect ? OnvifMedia.playbackUrl(soap.stream(endpoint, profile, auth), auth) : null);
        } catch (ResponseStatusException error) {
            if (error.getStatusCode().value() == 404) throw new RecordingPlans.Missing();
            throw new IllegalStateException("ONVIF 录像来源不可用");
        }
    }
}
