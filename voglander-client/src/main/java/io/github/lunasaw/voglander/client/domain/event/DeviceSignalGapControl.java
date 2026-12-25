package io.github.lunasaw.voglander.client.domain.event;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import io.github.lunasaw.voglander.client.domain.event.DeviceSignal.NameValuePair;
import io.github.lunasaw.voglander.common.enums.event.DeviceEventGapReasonEnum;
import io.github.lunasaw.voglander.common.enums.event.DeviceEventProtocolEnum;

/**
 * Independent control input for confirmed observation gaps ({@code OFFLINE}, {@code DELETED},
 * {@code SUBSCRIPTION_LOST}, {@code OBSERVATION_GAP}). Never writes {@code tb_event_signal}.
 */
public record DeviceSignalGapControl(
    String siteId,
    DeviceEventProtocolEnum protocol,
    String deviceId,
    String channelId,
    String registrationId,
    String channelRegistrationId,
    long authVersion,
    String sourceId,
    String eventType,
    String topicNamespaceUri,
    String topicLocalPath,
    List<NameValuePair> stableSources,
    List<NameValuePair> stableKeys,
    String propertyName,
    long expectedCaptureEpoch,
    String subscriptionEpoch,
    DeviceEventGapReasonEnum gapReason,
    String gapAt
) {
    public DeviceSignalGapControl {
        stableSources = copyList(stableSources);
        stableKeys = copyList(stableKeys);
    }

    private static List<NameValuePair> copyList(List<NameValuePair> input) {
        if (input == null || input.isEmpty()) {
            return List.of();
        }
        return Collections.unmodifiableList(new ArrayList<>(input));
    }

    public static Builder builder() {
        return new Builder();
    }

    public static final class Builder {
        private String siteId;
        private DeviceEventProtocolEnum protocol = DeviceEventProtocolEnum.ONVIF;
        private String deviceId;
        private String channelId;
        private String registrationId;
        private String channelRegistrationId;
        private long authVersion = 1L;
        private String sourceId;
        private String eventType = "motion.detected";
        private String topicNamespaceUri;
        private String topicLocalPath;
        private List<NameValuePair> stableSources = List.of();
        private List<NameValuePair> stableKeys = List.of();
        private String propertyName;
        private long expectedCaptureEpoch = 1L;
        private String subscriptionEpoch;
        private DeviceEventGapReasonEnum gapReason;
        private String gapAt;

        public Builder siteId(String siteId) { this.siteId = siteId; return this; }
        public Builder protocol(DeviceEventProtocolEnum protocol) { this.protocol = protocol; return this; }
        public Builder deviceId(String deviceId) { this.deviceId = deviceId; return this; }
        public Builder channelId(String channelId) { this.channelId = channelId; return this; }
        public Builder registrationId(String registrationId) { this.registrationId = registrationId; return this; }
        public Builder channelRegistrationId(String channelRegistrationId) { this.channelRegistrationId = channelRegistrationId; return this; }
        public Builder authVersion(long authVersion) { this.authVersion = authVersion; return this; }
        public Builder sourceId(String sourceId) { this.sourceId = sourceId; return this; }
        public Builder eventType(String eventType) { this.eventType = eventType; return this; }
        public Builder topicNamespaceUri(String topicNamespaceUri) { this.topicNamespaceUri = topicNamespaceUri; return this; }
        public Builder topicLocalPath(String topicLocalPath) { this.topicLocalPath = topicLocalPath; return this; }
        public Builder stableSources(List<NameValuePair> stableSources) { this.stableSources = stableSources; return this; }
        public Builder stableKeys(List<NameValuePair> stableKeys) { this.stableKeys = stableKeys; return this; }
        public Builder propertyName(String propertyName) { this.propertyName = propertyName; return this; }
        public Builder expectedCaptureEpoch(long expectedCaptureEpoch) { this.expectedCaptureEpoch = expectedCaptureEpoch; return this; }
        public Builder subscriptionEpoch(String subscriptionEpoch) { this.subscriptionEpoch = subscriptionEpoch; return this; }
        public Builder gapReason(DeviceEventGapReasonEnum gapReason) { this.gapReason = gapReason; return this; }
        public Builder gapAt(String gapAt) { this.gapAt = gapAt; return this; }

        public DeviceSignalGapControl build() {
            return new DeviceSignalGapControl(
                siteId, protocol, deviceId, channelId, registrationId, channelRegistrationId,
                authVersion, sourceId, eventType, topicNamespaceUri, topicLocalPath,
                stableSources, stableKeys, propertyName, expectedCaptureEpoch,
                subscriptionEpoch, gapReason, gapAt
            );
        }
    }
}
