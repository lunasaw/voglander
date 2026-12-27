package io.github.lunasaw.voglander.client.domain.event;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import io.github.lunasaw.voglander.common.enums.event.DeviceEventDedupStrategyEnum;
import io.github.lunasaw.voglander.common.enums.event.DeviceEventProtocolEnum;
import io.github.lunasaw.voglander.common.enums.event.DeviceSignalTypeEnum;

/**
 * Immutable normalized internal signal submitted by protocol adapters to the V1 event domain.
 * Distinct from the legacy {@link DeviceEvent} inbound envelope.
 */
public record DeviceSignal(
    String signalId,
    DeviceEventProtocolEnum protocol,
    String siteId,
    String deviceId,
    String channelId,
    String registrationId,
    String channelRegistrationId,
    long authVersion,
    String deviceName,
    String channelName,
    String eventType,
    String originalType,
    DeviceSignalTypeEnum signalType,
    Boolean active,
    DeviceEventDedupStrategyEnum dedupStrategy,
    long captureEpoch,
    String subscriptionEpoch,
    String receivedAt,
    String rawOccurredAt,
    String sourceNotificationId,
    String sourceNotificationScope,
    String sourceEventId,
    String correlationScope,
    String sourceSequence,
    String sequenceScope,
    boolean crossGapResetSafeSequence,
    String description,
    String sourceLevel,
    String topicNamespaceUri,
    String topicLocalPath,
    List<NameValuePair> stableSources,
    List<NameValuePair> stableKeys,
    String propertyName,
    String propertyOperation,
    String gbPacketDeviceId,
    String gbSn,
    String gbAlarmMethod,
    String gbAlarmType,
    List<NameValuePair> diagnosticAttributes
) {
    /**
     * Lossless name-value pair preserving duplicate entries (unlike {@code Map<String, String>}).
     */
    public record NameValuePair(String name, String value) {}

    public DeviceSignal {
        stableSources = copyList(stableSources);
        stableKeys = copyList(stableKeys);
        diagnosticAttributes = copyList(diagnosticAttributes);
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
        private String signalId;
        private DeviceEventProtocolEnum protocol;
        private String siteId;
        private String deviceId;
        private String channelId;
        private String registrationId;
        private String channelRegistrationId;
        private long authVersion = 1L;
        private String deviceName;
        private String channelName;
        private String eventType = "motion.detected";
        private String originalType;
        private DeviceSignalTypeEnum signalType;
        private Boolean active;
        private DeviceEventDedupStrategyEnum dedupStrategy;
        private long captureEpoch = 1L;
        private String subscriptionEpoch;
        private String receivedAt;
        private String rawOccurredAt;
        private String sourceNotificationId;
        private String sourceNotificationScope;
        private String sourceEventId;
        private String correlationScope;
        private String sourceSequence;
        private String sequenceScope;
        private boolean crossGapResetSafeSequence;
        private String description;
        private String sourceLevel;
        private String topicNamespaceUri;
        private String topicLocalPath;
        private List<NameValuePair> stableSources = List.of();
        private List<NameValuePair> stableKeys = List.of();
        private String propertyName;
        private String propertyOperation;
        private String gbPacketDeviceId;
        private String gbSn;
        private String gbAlarmMethod;
        private String gbAlarmType;
        private List<NameValuePair> diagnosticAttributes = List.of();

        public Builder signalId(String signalId) { this.signalId = signalId; return this; }
        public Builder protocol(DeviceEventProtocolEnum protocol) { this.protocol = protocol; return this; }
        public Builder siteId(String siteId) { this.siteId = siteId; return this; }
        public Builder deviceId(String deviceId) { this.deviceId = deviceId; return this; }
        public Builder channelId(String channelId) { this.channelId = channelId; return this; }
        public Builder registrationId(String registrationId) { this.registrationId = registrationId; return this; }
        public Builder channelRegistrationId(String channelRegistrationId) { this.channelRegistrationId = channelRegistrationId; return this; }
        public Builder authVersion(long authVersion) { this.authVersion = authVersion; return this; }
        public Builder deviceName(String deviceName) { this.deviceName = deviceName; return this; }
        public Builder channelName(String channelName) { this.channelName = channelName; return this; }
        public Builder eventType(String eventType) { this.eventType = eventType; return this; }
        public Builder originalType(String originalType) { this.originalType = originalType; return this; }
        public Builder signalType(DeviceSignalTypeEnum signalType) { this.signalType = signalType; return this; }
        public Builder active(Boolean active) { this.active = active; return this; }
        public Builder dedupStrategy(DeviceEventDedupStrategyEnum dedupStrategy) { this.dedupStrategy = dedupStrategy; return this; }
        public Builder captureEpoch(long captureEpoch) { this.captureEpoch = captureEpoch; return this; }
        public Builder subscriptionEpoch(String subscriptionEpoch) { this.subscriptionEpoch = subscriptionEpoch; return this; }
        public Builder receivedAt(String receivedAt) { this.receivedAt = receivedAt; return this; }
        public Builder rawOccurredAt(String rawOccurredAt) { this.rawOccurredAt = rawOccurredAt; return this; }
        public Builder sourceNotificationId(String sourceNotificationId) { this.sourceNotificationId = sourceNotificationId; return this; }
        public Builder sourceNotificationScope(String sourceNotificationScope) { this.sourceNotificationScope = sourceNotificationScope; return this; }
        public Builder sourceEventId(String sourceEventId) { this.sourceEventId = sourceEventId; return this; }
        public Builder correlationScope(String correlationScope) { this.correlationScope = correlationScope; return this; }
        public Builder sourceSequence(String sourceSequence) { this.sourceSequence = sourceSequence; return this; }
        public Builder sequenceScope(String sequenceScope) { this.sequenceScope = sequenceScope; return this; }
        public Builder crossGapResetSafeSequence(boolean crossGapResetSafeSequence) { this.crossGapResetSafeSequence = crossGapResetSafeSequence; return this; }
        public Builder description(String description) { this.description = description; return this; }
        public Builder sourceLevel(String sourceLevel) { this.sourceLevel = sourceLevel; return this; }
        public Builder topicNamespaceUri(String topicNamespaceUri) { this.topicNamespaceUri = topicNamespaceUri; return this; }
        public Builder topicLocalPath(String topicLocalPath) { this.topicLocalPath = topicLocalPath; return this; }
        public Builder stableSources(List<NameValuePair> stableSources) { this.stableSources = stableSources; return this; }
        public Builder stableKeys(List<NameValuePair> stableKeys) { this.stableKeys = stableKeys; return this; }
        public Builder propertyName(String propertyName) { this.propertyName = propertyName; return this; }
        public Builder propertyOperation(String propertyOperation) { this.propertyOperation = propertyOperation; return this; }
        public Builder gbPacketDeviceId(String gbPacketDeviceId) { this.gbPacketDeviceId = gbPacketDeviceId; return this; }
        public Builder gbSn(String gbSn) { this.gbSn = gbSn; return this; }
        public Builder gbAlarmMethod(String gbAlarmMethod) { this.gbAlarmMethod = gbAlarmMethod; return this; }
        public Builder gbAlarmType(String gbAlarmType) { this.gbAlarmType = gbAlarmType; return this; }
        public Builder diagnosticAttributes(List<NameValuePair> diagnosticAttributes) { this.diagnosticAttributes = diagnosticAttributes; return this; }

        public DeviceSignal build() {
            return new DeviceSignal(
                signalId, protocol, siteId, deviceId, channelId, registrationId, channelRegistrationId,
                authVersion, deviceName, channelName, eventType, originalType, signalType, active,
                dedupStrategy, captureEpoch, subscriptionEpoch, receivedAt, rawOccurredAt,
                sourceNotificationId, sourceNotificationScope, sourceEventId, correlationScope,
                sourceSequence, sequenceScope, crossGapResetSafeSequence, description, sourceLevel,
                topicNamespaceUri, topicLocalPath, stableSources, stableKeys, propertyName,
                propertyOperation, gbPacketDeviceId, gbSn, gbAlarmMethod, gbAlarmType, diagnosticAttributes
            );
        }
    }
}
