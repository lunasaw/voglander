package io.github.lunasaw.voglander.web.maintenance;

import static io.github.lunasaw.voglander.manager.event.EventMaintenance.require;

import java.io.IOException;
import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.TreeMap;

import io.github.lunasaw.voglander.manager.event.EventMaintenance.Action;
import io.github.lunasaw.voglander.manager.event.EventMaintenance.Change;
import io.github.lunasaw.voglander.manager.event.EventMaintenance.Principal;
import io.github.lunasaw.voglander.manager.event.EventMaintenance.RuleVersion;
import io.github.lunasaw.voglander.manager.event.EventMaintenance.Target;
import io.github.lunasaw.voglander.manager.event.EventPlatformProperties;
import io.github.lunasaw.voglander.manager.event.EventResourceAclManager.Effect;
import io.github.lunasaw.voglander.manager.event.EventResourceAclManager.PrincipalType;
import io.github.lunasaw.voglander.manager.event.EventResourceAclManager.ScopeType;

/** UTF-8 properties with strict field consumption. Unrecognized keys must never widen an operation. */
record EventMaintenanceInput(String batch, String site, List<Change> changes) {

    static Properties properties(byte[] bytes) throws IOException {
        var properties = new Properties() {
            @Override
            public synchronized Object put(Object key, Object value) {
                require(!containsKey(key), "DUPLICATE_INPUT_KEY");
                return super.put(key, value);
            }
        };
        properties.load(new StringReader(new String(bytes, StandardCharsets.UTF_8)));
        return properties;
    }

    static EventMaintenanceInput parse(byte[] bytes) throws IOException {
        Properties properties = properties(bytes);
        String batch = (String) properties.remove("batch");
        String site = (String) properties.remove("site");
        require(batch != null && batch.matches("[A-Za-z0-9_.-]{1,100}"), "INVALID_BATCH");
        require(EventPlatformProperties.isValidSiteId(site), "INVALID_SITE");
        Map<Integer, Map<String, String>> groups = new TreeMap<>();
        for (String key : properties.stringPropertyNames()) {
            require(key.matches("[1-9][0-9]*\\.[a-zA-Z]+"), "INVALID_FIELD");
            int delimiter = key.indexOf('.');
            int index = Integer.parseInt(key.substring(0, delimiter));
            groups.computeIfAbsent(index, ignored -> new HashMap<>())
                .put(key.substring(delimiter + 1), properties.getProperty(key));
        }
        require(!groups.isEmpty(), "EMPTY_REQUEST");
        List<Change> changes = new ArrayList<>();
        for (var entry : groups.entrySet()) {
            require(entry.getKey() == changes.size() + 1, "NONCONTIGUOUS_ITEMS");
            changes.add(parseChange(entry.getValue()));
        }
        return new EventMaintenanceInput(batch, site, List.copyOf(changes));
    }

    private static Change parseChange(Map<String, String> fields) {
        Action action = switch (required(fields, "action")) {
            case "inspect" -> Action.INSPECT;
            case "reconcile" -> Action.RECONCILE;
            case "set-zone" -> Action.SET_ZONE;
            case "rotate" -> Action.ROTATE;
            case "grant" -> Action.GRANT;
            case "revoke" -> Action.REVOKE;
            default -> throw new IllegalArgumentException("Unknown action");
        };
        boolean acl = action == Action.GRANT || action == Action.REVOKE;
        boolean inspect = action == Action.INSPECT;
        String reason = inspect ? null : required(fields, "reason");
        Principal principal = null;
        if (acl || inspect && fields.containsKey("principal")) {
            principal = new Principal(PrincipalType.valueOf(required(fields, "principal")), positive(fields, "principalId"));
        }
        ScopeType scope = acl ? ScopeType.valueOf(required(fields, "scope")) : null;
        boolean site = scope == ScopeType.SITE;
        boolean channel = scope == ScopeType.CHANNEL
            || ((action == Action.ROTATE || inspect) && fields.containsKey("channelId"));
        String deviceId = site ? null : inspect && !fields.containsKey("deviceId") ? null : required(fields, "deviceId");
        String channelId = channel ? required(fields, "channelId") : null;
        require(channelId == null || deviceId != null, "PARENT_REQUIRED");
        boolean exact = !inspect && !site && action != Action.RECONCILE;
        boolean historical = false;
        if (acl && exact && fields.containsKey("historical")) {
            historical = switch (required(fields, "historical")) {
                case "true" -> true;
                case "false" -> false;
                default -> throw new IllegalArgumentException("Invalid historical flag");
            };
        }
        Target target = new Target(deviceId, channelId, exact ? id(fields, "registrationId") : null,
            exact && channel ? id(fields, "channelRegistrationId") : null,
            exact ? positive(fields, "authVersion") : null, historical);
        String assetVersion = null;
        List<String> channels = List.of();
        if (action == Action.RECONCILE || action == Action.ROTATE) {
            assetVersion = required(fields, "assetVersion");
            require(assetVersion.matches("[a-f0-9]{64}"), "INVALID_ASSET_VERSION");
        }
        if (action == Action.RECONCILE && fields.containsKey("confirmedChannels")) {
            channels = List.of(required(fields, "confirmedChannels").split(",", -1));
            require(channels.stream().distinct().count() == channels.size()
                && channels.stream().allMatch(s -> !s.isBlank() && s.equals(s.strip()) && s.length() <= 64),
                "INVALID_CHANNELS");
        }
        String expectedZone = action == Action.SET_ZONE ? required(fields, "expectedZone") : null;
        String zone = action == Action.SET_ZONE || action == Action.ROTATE && !channel && fields.containsKey("zone")
            ? required(fields, "zone") : null;
        Effect effect = action == Action.GRANT ? Effect.valueOf(required(fields, "effect")) : null;
        RuleVersion expected = null;
        if (action == Action.REVOKE || action == Action.GRANT && fields.containsKey("aclId")) {
            String time = required(fields, "updatedAt");
            require(time.length() == 30 && time.endsWith("Z"), "INVALID_RULE_TIME");
            Instant.parse(time);
            expected = new RuleVersion(id(fields, "aclId"), Effect.valueOf(required(fields, "expectedEffect")), time);
        }
        require(fields.isEmpty(), "UNEXPECTED_FIELD");
        return new Change(action, reason, target, assetVersion, channels, expectedZone, zone,
            principal, scope, effect, expected);
    }

    private static String required(Map<String, String> fields, String key) {
        String value = fields.remove(key);
        require(value != null && !value.isBlank() && value.equals(value.strip())
            && value.chars().noneMatch(Character::isISOControl), "INVALID_OR_MISSING_FIELD");
        return value;
    }

    private static String id(Map<String, String> fields, String key) {
        String value = required(fields, key);
        require(value.matches("[a-f0-9]{32}"), "INVALID_ID");
        return value;
    }

    private static long positive(Map<String, String> fields, String key) {
        String value = required(fields, key);
        require(value.matches("[1-9][0-9]*"), "INVALID_NUMBER");
        return Long.parseLong(value);
    }
}
