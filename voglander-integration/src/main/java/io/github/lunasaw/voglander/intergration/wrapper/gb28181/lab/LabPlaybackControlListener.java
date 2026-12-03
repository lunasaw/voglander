package io.github.lunasaw.voglander.intergration.wrapper.gb28181.lab;

import java.util.HashMap;
import java.util.Map;

import io.github.lunasaw.gb28181.common.entity.mansrtsp.ManSrtspRequest;
import io.github.lunasaw.gbproxy.client.eventbus.event.ClientInfoEvent;
import io.github.lunasaw.voglander.intergration.wrapper.gb28181.config.properties.VoglanderSipClientProperties;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

/** Captures MANSRTSP at the simulated SIP device, not at the HTTP caller. */
@Component
@RequiredArgsConstructor
@ConditionalOnProperty(name = "voglander.protocol-lab.enabled", havingValue = "true")
public class LabPlaybackControlListener {

    private final LabCommandState commandState;
    private final VoglanderSipClientProperties properties;
    private final LabChannelHolder channels;

    @EventListener
    public void onInfo(ClientInfoEvent event) {
        String user = event.getUserId();
        String configured = properties.getClientId();
        ManSrtspRequest request = event.getParsed();
        if (request == null || request.getMethod() == null || configured == null || user == null
            || (!configured.equals(user) && !channels.ownsChannel(configured, user))) {
            return;
        }
        Map<String, Object> data = new HashMap<>();
        data.put("deviceId", user);
        data.put("method", request.getMethod());
        if (request.getCSeq() != null) data.put("cSeq", request.getCSeq());
        if (request.getScale() != null) data.put("scale", request.getScale());
        if (request.getRange() != null) data.put("range", request.getRange());
        if (request.getPauseTime() != null) data.put("pauseTime", request.getPauseTime());
        commandState.record("playback", data);
    }
}
