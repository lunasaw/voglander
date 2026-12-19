package io.github.lunasaw.voglander.web.api.onvif;

import java.time.Instant;

import io.github.lunasaw.voglander.intergration.wrapper.gb28181.cascade.managed.ManagedProtocol;
import io.github.lunasaw.voglander.intergration.wrapper.gb28181.cascade.managed.ManagedSource;
import io.github.lunasaw.voglander.manager.domaon.dto.cascade.CascadeChannelDTO;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

@Component
@RequiredArgsConstructor
@ConditionalOnProperty(name = ManagedProtocol.ENABLED, havingValue = "true")
final class ManagedOnvifSource implements ManagedSource {
    private final OnvifCascadeLiveSource live;
    private final ObjectProvider<OnvifCascadeArchiveSource> archives;

    @Override public Input resolve(CascadeChannelDTO channel, Instant from, Instant to) {
        if (from != null) return archives.getObject().replayInput(channel, from, to);
        var source = live.resolve(channel);
        var auth = source.auth();
        return new Input(source.stream(), auth == null ? "" : auth.username(),
            auth == null ? "" : auth.password(), null, null);
    }
}
