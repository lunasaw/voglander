package io.github.lunasaw.voglander.service.event;

import java.util.Comparator;
import java.util.List;
import java.util.Objects;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

import io.github.lunasaw.voglander.common.enums.event.DeviceEventDedupStrategyEnum;
import io.github.lunasaw.voglander.manager.event.DeviceEventCanonicalCodec;
import io.github.lunasaw.voglander.manager.event.EventPlatformProperties;

/**
 * Local operator approvals only. No camera address, credential, topic alias or login session can be
 * supplied through the event API. A physical replacement must be approved with its new registration ID.
 */
@ConfigurationProperties(prefix = "voglander.event.onvif", ignoreUnknownFields = false)
public record OnvifCollectionProperties(boolean enabled, String siteId, List<Target> devices,
                                        @DefaultValue("2") int workers) {
    // Four serial pulls with the SDK's eight-second deadline leave time for renewal and dispatch
    // within the 45-second owner window. Reject an unschedulable rollout before contacting cameras.
    private static final int MAX_TARGETS_PER_WORKER = 4;

    public OnvifCollectionProperties {
        devices = immutable(devices);
        if (workers < 1 || workers > 16 || devices.size() > 64 || enabled && devices.size() > workers * MAX_TARGETS_PER_WORKER
                || enabled && (devices.isEmpty() || !EventPlatformProperties.isValidSiteId(siteId))
                || devices.stream().map(Target::cameraId).distinct().count() != devices.size()
                || devices.stream().map(Target::registrationId).distinct().count() != devices.size()) {
            throw new IllegalArgumentException("Invalid or ambiguous ONVIF collection approvals");
        }
    }

    static OnvifCollectionProperties disabled() {
        return new OnvifCollectionProperties(false, null, List.of(), 2);
    }

    public record Target(String cameraId, String registrationId, long authVersion, TopicPolicy cellMotion,
                         TopicPolicy motionAlarm, List<Channel> channels) {
        public Target {
            channels = immutable(channels).stream().sorted(Comparator.comparing(Channel::value)).toList();
            if (cameraId == null || !cameraId.matches("[a-zA-Z0-9_.-]{1,57}") || !validId(registrationId)
                    || authVersion < 1 || cellMotion == null && motionAlarm == null || channels.size() > 512
                    || channels.stream().map(Channel::name).distinct().count() > 1
                    || channels.stream().map(Channel::value).distinct().count() != channels.size()
                    || channels.stream().map(Channel::channelId).distinct().count() != channels.size()
                    || channels.stream().map(Channel::registrationId).distinct().count() != channels.size()) {
                throw new IllegalArgumentException("Invalid ONVIF camera approval");
            }
            if (!channels.isEmpty()) {
                String key = channels.get(0).name();
                if (cellMotion != null && !cellMotion.sourceNames().contains(key)
                        || motionAlarm != null && !motionAlarm.sourceNames().contains(key)) {
                    throw new IllegalArgumentException("Channel discriminator is not part of every approved source");
                }
            }
        }

        public String deviceId() {
            return "onvif-" + cameraId;
        }

        boolean permitsUnmappedDevice() {
            return (cellMotion == null || cellMotion.deviceWide()) && (motionAlarm == null || motionAlarm.deviceWide());
        }

        public int topicMask() {
            return (cellMotion == null ? 0 : 1) | (motionAlarm == null ? 0 : 2);
        }

        public TopicPolicy policy(String path) {
            return switch (path) {
                case DeviceEventCanonicalCodec.ONVIF_TOPIC_CELL_MOTION -> cellMotion;
                case DeviceEventCanonicalCodec.ONVIF_TOPIC_VIDEO_SOURCE_MOTION -> motionAlarm;
                default -> null;
            };
        }

        /** Only the declared rules are persisted, as a digest. Channel generations are separately fenced. */
        public String digest(DeviceEventCanonicalCodec codec) {
            return codec.encodeAndHash(List.of("system-pull-v1", cameraId, registrationId,
                cellMotion == null ? List.of() : cellMotion.identity(),
                motionAlarm == null ? List.of() : motionAlarm.identity(),
                channels.stream().map(ch -> List.of(ch.name(), ch.value(), ch.channelId())).toList())).sha256Hex();
        }

        @Override
        public String toString() {
            return "Target[topics=" + topicMask() + ", channels=" + channels.size() + "]";
        }
    }

    public record Channel(String name, String value, String channelId, String registrationId, long authVersion) {
        public Channel {
            if (!validName(name, 256) || !safeValue(value, 256) || !safeValue(channelId, 64)
                    || !validId(registrationId) || authVersion < 1) {
                throw new IllegalArgumentException("Invalid ONVIF channel approval");
            }
        }

        @Override
        public String toString() {
            return "Channel[redacted]";
        }
    }

    /**
     * Every configured identity name must occur at least once. The original lists retain duplicates.
     * deviceWide explicitly attests a single equivalent property even without Source or Key items.
     */
    public record TopicPolicy(String strategy, List<String> sourceNames, List<String> keyNames,
                              List<String> sequenceScopes, String notificationScope, String correlationScope,
                              boolean resetSafe, boolean deviceWide) {
        public TopicPolicy {
            sourceNames = names(sourceNames, 64, 256);
            keyNames = names(keyNames, 64, 256);
            sequenceScopes = names(sequenceScopes, 64, 128);
            var selected = DeviceEventDedupStrategyEnum.fromWire(strategy);
            if (selected == null || selected == DeviceEventDedupStrategyEnum.GB1
                    || selected == DeviceEventDedupStrategyEnum.ID1 && notificationScope == null
                    || notificationScope != null && !validName(notificationScope, 128)
                    || correlationScope != null && !validName(correlationScope, 128)
                    || (selected == DeviceEventDedupStrategyEnum.ON1_SEQ || resetSafe) && sequenceScopes.isEmpty()
                    || deviceWide != (sourceNames.isEmpty() && keyNames.isEmpty())
                    || sourceNames.contains("Zone") || keyNames.contains("Zone")) {
                throw new IllegalArgumentException("Invalid ONVIF topic identity or order policy");
            }
        }

        private List<Object> identity() {
            return List.of(strategy, sourceNames, keyNames, sequenceScopes,
                Objects.toString(notificationScope, ""), Objects.toString(correlationScope, ""),
                Boolean.toString(resetSafe), Boolean.toString(deviceWide));
        }

        @Override
        public String toString() {
            return "TopicPolicy[strategy=" + strategy + "]";
        }
    }

    private static <T> List<T> immutable(List<T> items) {
        return items == null ? List.of() : List.copyOf(items);
    }

    private static List<String> names(List<String> items, int count, int length) {
        List<String> values = immutable(items);
        if (values.size() > count || values.stream().anyMatch(value -> !validName(value, length))
                || values.stream().distinct().count() != values.size()) {
            throw new IllegalArgumentException("Invalid ONVIF policy fields");
        }
        return values.stream().sorted().toList();
    }

    private static boolean validId(String id) {
        return id != null && id.matches("[0-9a-f]{32}");
    }

    private static boolean validName(String text, int bound) {
        return safeValue(text, bound) && text.matches("[a-zA-Z0-9._:-]+");
    }

    private static boolean safeValue(String text, int bound) {
        return text != null && !text.isBlank() && text.length() <= bound && !text.contains("://")
            && text.codePoints().noneMatch(Character::isISOControl);
    }
}
