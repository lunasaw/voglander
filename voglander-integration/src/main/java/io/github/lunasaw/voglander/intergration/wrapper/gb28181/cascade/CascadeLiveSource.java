package io.github.lunasaw.voglander.intergration.wrapper.gb28181.cascade;

import io.github.lunasaw.voglander.manager.domaon.dto.cascade.CascadeChannelDTO;

/** Protocol adapters supply a ready, node-specific stream. No SIP details or credentials cross this boundary. */
public interface CascadeLiveSource {
    boolean supports(Integer deviceType);
    default boolean supports(Integer deviceType, String deviceId) { return supports(deviceType); }
    Stream acquire(CascadeChannelDTO channel);
    default boolean routesNativeArchive() { return false; }
    default boolean supportsNativeArchive(Integer type, String deviceId) {
        return routesNativeArchive() && supports(type, deviceId);
    }
    default Stream acquireNativeArchive(CascadeChannelDTO channel, java.time.Instant from, java.time.Instant to) {
        throw new UnsupportedOperationException();
    }

    record Stream(String host, String secret, String vhost, String app, String stream, Runnable release, String archiveCallId) {
        public Stream(String host, String secret, String vhost, String app, String stream, Runnable release) {
            this(host, secret, vhost, app, stream, release, null);
        }
        @Override public String toString() {
            return "Cascade live stream " + app + "/" + stream;
        }
    }
}
