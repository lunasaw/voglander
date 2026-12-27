package io.github.lunasaw.voglander.manager.event;

import java.util.List;

import io.github.lunasaw.voglander.manager.event.EventResourceAclManager.Effect;
import io.github.lunasaw.voglander.manager.event.EventResourceAclManager.PrincipalType;
import io.github.lunasaw.voglander.manager.event.EventResourceAclManager.ScopeType;

/** Internal, protected local operations. None of these records are accepted or returned by HTTP. */
public final class EventMaintenance {
    private EventMaintenance() {}

    public enum Action { INSPECT, RECONCILE, SET_ZONE, ROTATE, GRANT, REVOKE }
    public enum Mode { PREVIEW, APPLY, VERIFY }

    public record Target(String deviceId, String channelId, String registrationId, String channelRegistrationId,
                         Long authVersion, boolean historical) {}

    public record Principal(PrincipalType type, long id) {}

    public record RuleVersion(String aclId, Effect effect, String updatedAt) {}

    public record Change(Action action, String reason, Target target, String assetVersion, List<String> confirmedChannels,
                         String expectedZone, String zone, Principal principal, ScopeType scope,
                         Effect effect, RuleVersion expectedRule) {
        public Change {
            confirmedChannels = List.copyOf(confirmedChannels);
        }
    }

    public record Asset(long id, String deviceId, String protocol, String assetVersion, List<String> channels) {}

    public record Registration(String protocol, String deviceId, String channelId, String registrationId,
                               String channelRegistrationId, long authVersion, String status, String zone) {}

    public record Rule(String aclId, String principalType, long principalId, String scope, String registrationId,
                       String channelRegistrationId, String effect, String updatedAt) {}

    public record Access(String principalType, long principalId, List<Long> enabledRoles, boolean menu,
                         boolean functionPermission, String mode, List<String> allowedRegistrations,
                         List<String> allowedChannels, List<String> deniedRegistrations, List<String> deniedChannels) {}

    /** A deterministic, credential-free view used for both operator review and post-commit comparison. */
    public record View(List<Asset> assets, List<Registration> registrations, List<Rule> rules, List<Access> access,
                       List<String> findings) {
        public View {
            assets = List.copyOf(assets);
            registrations = List.copyOf(registrations);
            rules = List.copyOf(rules);
            access = List.copyOf(access);
            findings = List.copyOf(findings);
        }
    }

    public record Result(View before, View after, List<String> changes) {
        public Result {
            changes = List.copyOf(changes);
        }
    }

    public static final class Rejected extends IllegalArgumentException {
        public Rejected(String code) {
            super(code);
        }
    }

    public static void require(boolean condition, String code) {
        if (!condition) {
            throw new Rejected(code);
        }
    }
}
