package io.github.lunasaw.voglander.service.event;

import java.io.IOException;
import java.time.Duration;
import java.util.List;

import io.github.lunasaw.voglander.client.domain.event.DeviceSignal.NameValuePair;
import io.github.lunasaw.voglander.common.enums.event.DeviceEventGapReasonEnum;
import io.github.lunasaw.voglander.common.enums.event.DeviceEventDiagnosticCode;
import io.github.lunasaw.voglander.service.event.OnvifCollectionProperties.Target;

/** A private system session. Connection details and credentials never cross this boundary. */
public interface OnvifPullPoint {
    record Notice(String namespaceUri, String path, String operation, String deviceTime,
                  List<NameValuePair> sources, List<NameValuePair> keys, List<NameValuePair> data) {
        public Notice {
            sources = List.copyOf(sources);
            keys = List.copyOf(keys);
            data = List.copyOf(data);
        }

        @Override
        public String toString() {
            return "Notice[redacted]";
        }
    }

    record Lifetime(String current, String termination) {}

    record Batch(Lifetime lifetime, List<Notice> notices, List<DeviceEventDiagnosticCode> rejected) {
        public Batch {
            notices = List.copyOf(notices);
            rejected = List.copyOf(rejected);
        }
    }

    /** A response was received, but no property from it can be trusted. Never carry the response or credentials. */
    final class RejectedBatch extends IOException {
        private static final long serialVersionUID = 1L;
        private final DeviceEventDiagnosticCode code;

        public RejectedBatch(DeviceEventDiagnosticCode code) {
            super(code.name());
            this.code = code;
        }

        public DeviceEventDiagnosticCode code() {
            return code;
        }
    }

    interface Session extends AutoCloseable {
        /** A verdict observed after the identity check for this specific subscription, if any. */
        DeviceEventGapReasonEnum interruption();
        String cameraName();
        int capabilities() throws IOException, InterruptedException;
        Lifetime subscribe(Duration lifetime) throws IOException, InterruptedException;
        void synchronize() throws IOException, InterruptedException;
        Batch pull(Duration wait, int limit) throws IOException, InterruptedException;
        Lifetime renew(Duration lifetime) throws IOException, InterruptedException;
        @Override
        void close() throws IOException, InterruptedException;
    }

    Session open(Target target) throws IOException, InterruptedException;
}
