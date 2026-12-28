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

    /** 业务层的录像类型和下载选项。未指定倍速的下载按原速请求。 */
    record ArchiveOptions(int recordType, boolean download, Integer speed) {
        public ArchiveOptions {
            if (recordType < 0 || recordType > 3 || speed != null && (!download || speed < 1)) {
                throw new IllegalArgumentException("Invalid archive options");
            }
        }

        boolean plainPlayback() {
            return !download && recordType == 0;
        }
    }

    default Stream acquireNativeArchive(CascadeChannelDTO channel, java.time.Instant from, java.time.Instant to,
                                        ArchiveOptions options) {
        if (!options.plainPlayback()) throw new UnsupportedOperationException();
        return acquireNativeArchive(channel, from, to);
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
