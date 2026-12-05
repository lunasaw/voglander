package io.github.lunasaw.voglander.intergration.wrapper.gb28181.cascade;

import io.github.lunasaw.voglander.manager.domaon.dto.cascade.CascadeChannelDTO;

/** Protocol adapters supply a ready, node-specific stream. No SIP details or credentials cross this boundary. */
public interface CascadeLiveSource {
    boolean supports(Integer deviceType);
    Stream acquire(CascadeChannelDTO channel);

    record Stream(String host, String secret, String vhost, String app, String stream, Runnable release) {
        @Override public String toString() {
            return "Cascade live stream " + app + "/" + stream;
        }
    }
}
