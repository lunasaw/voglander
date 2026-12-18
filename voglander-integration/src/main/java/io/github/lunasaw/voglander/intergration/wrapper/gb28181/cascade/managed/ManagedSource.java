package io.github.lunasaw.voglander.intergration.wrapper.gb28181.cascade.managed;

import java.net.URI;
import java.time.Instant;
import io.github.lunasaw.voglander.manager.domaon.dto.cascade.CascadeChannelDTO;

/** The camera is resolved locally. No ONVIF address or credential is sent to another site. */
public interface ManagedSource {
    record Input(URI uri, String username, String password, Instant from, Instant to) {
        @Override public String toString() { return "Managed ONVIF input"; }
    }

    Input resolve(CascadeChannelDTO channel, Instant from, Instant to);
}
