package io.github.lunasaw.voglander.manager.event;

import static io.github.lunasaw.voglander.manager.event.EventMaintenance.require;

import java.time.Clock;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

import com.alibaba.fastjson2.JSON;

import io.github.lunasaw.voglander.client.domain.event.RegistrationStatus;
import io.github.lunasaw.voglander.client.domain.event.ResolvedEventSource;
import io.github.lunasaw.voglander.manager.event.EventMaintenance.Access;
import io.github.lunasaw.voglander.manager.event.EventMaintenance.Action;
import io.github.lunasaw.voglander.manager.event.EventMaintenance.Asset;
import io.github.lunasaw.voglander.manager.event.EventMaintenance.Change;
import io.github.lunasaw.voglander.manager.event.EventMaintenance.Mode;
import io.github.lunasaw.voglander.manager.event.EventMaintenance.Registration;
import io.github.lunasaw.voglander.manager.event.EventMaintenance.Rejected;
import io.github.lunasaw.voglander.manager.event.EventMaintenance.Result;
import io.github.lunasaw.voglander.manager.event.EventMaintenance.Rule;
import io.github.lunasaw.voglander.manager.event.EventMaintenance.Target;
import io.github.lunasaw.voglander.manager.event.EventMaintenance.View;
import io.github.lunasaw.voglander.manager.event.EventResourceAclManager.ScopeType;
import io.github.lunasaw.voglander.repository.event.EventMaintenanceStore;
import io.github.lunasaw.voglander.repository.event.EventMaintenanceStore.Channel;
import io.github.lunasaw.voglander.repository.event.EventMaintenanceStore.Device;
import io.github.lunasaw.voglander.repository.event.EventMaintenanceStore.Subject;
import io.github.lunasaw.voglander.repository.event.EventRegistrationIdentityStore;
import io.github.lunasaw.voglander.repository.event.EventRegistrationIdentityStore.ChannelRegistrationRow;
import io.github.lunasaw.voglander.repository.event.EventRegistrationIdentityStore.DeviceRegistrationRow;
import io.github.lunasaw.voglander.repository.event.EventResourceAclStore;
import io.github.lunasaw.voglander.repository.event.EventResourceAclStore.AclRuleRow;

/** Local-only, explicitly assembled. Every mutation and its readback share a single transaction. */
public final class EventMaintenanceManager {
    private final EventMaintenanceStore store;
    private final EventRegistrationIdentityStore registrations;
    private final EventRegistrationIdentityManager identities;
    private final EventResourceAclStore acl;
    private final EventPlatformProperties properties;
    private final Clock clock;

    public EventMaintenanceManager(String url, String username, String password, EventPlatformProperties properties,
                                   Clock clock, boolean writable) {
        this.properties = properties;
        this.clock = clock;
        this.store = new EventMaintenanceStore(url, username, password, writable);
        this.registrations = store.registrations();
        this.identities = new EventRegistrationIdentityManager(registrations, properties, clock);
        this.acl = store.acl();
    }

    public Result process(String site, Change change, Mode mode, String expectedVersion) {
        require(properties.validatedSiteId().filter(site::equals).isPresent(), "SITE_MISMATCH");
        boolean write = mode == Mode.APPLY;
        require(!write || change.action() != Action.INSPECT, "READ_ONLY_ACTION");
        return store.transaction(write, () -> {
            List<String> missing = store.missingTables();
            if (!missing.isEmpty()) {
                require(change.action() == Action.INSPECT, "MIGRATION_REQUIRED");
                List<String> findings = new ArrayList<>(store.migrationHistory());
                missing.forEach(name -> findings.add("MISSING_TABLE:" + name));
                View report = new View(List.of(), List.of(), List.of(), List.of(), findings);
                return new Result(report, report, List.of());
            }
            require(identities.currentSiteId().filter(site::equals).isPresent(), "SITE_CONFLICT");
            Snapshot current = read(site, change, write);
            if (mode == Mode.VERIFY) {
                return new Result(current.view(), current.view(), List.of());
            }
            if (change.action() == Action.INSPECT) {
                return new Result(current.view(), current.view(), List.of());
            }
            if (change.scope() != null) {
                return applyRule(site, change, current, write, expectedVersion);
            }
            return applyRegistration(site, change, current, write, expectedVersion);
        });
    }

    public static String version(View view) {
        return EventRegistrationIdentityManager.fingerprint(JSON.toJSONString(view));
    }

    private record Snapshot(View view, List<Device> devices, List<Channel> channels,
                            List<DeviceRegistrationRow> parents, List<ChannelRegistrationRow> children,
                            List<AclRuleRow> rules, List<Subject> subjects) {}

    private Snapshot read(String site, Change change, boolean lock) {
        Target target = change.target();
        String deviceId = target.deviceId();
        boolean inventory = change.action() == Action.INSPECT || change.scope() == null;
        List<String> findings = new ArrayList<>();
        findings.add("REQUIRED_TABLES_PRESENT");
        if (change.action() == Action.INSPECT) {
            findings.addAll(store.migrationHistory());
        }
        List<Device> devices = new ArrayList<>();
        List<Channel> channels = new ArrayList<>();
        if (inventory) {
            long cursor = 0;
            while (true) {
                List<Device> page = store.devicesAfter(cursor, deviceId, lock);
                if (page.isEmpty()) {
                    break;
                }
                devices.addAll(page);
                cursor = page.get(page.size() - 1).id();
            }
            cursor = 0;
            while (true) {
                List<Channel> page = store.channelsAfter(cursor, deviceId, null, lock);
                if (page.isEmpty()) {
                    break;
                }
                channels.addAll(page);
                cursor = page.get(page.size() - 1).id();
            }
        }
        List<DeviceRegistrationRow> parents = change.scope() == ScopeType.SITE
            ? List.of() : registrations.devices(site, deviceId, lock);
        List<ChannelRegistrationRow> children = change.scope() == ScopeType.SITE
            ? List.of() : registrations.channels(site, deviceId, lock);
        List<Subject> subjects = change.principal() == null ? List.of()
            : store.subjects(change.principal().type().name(), change.principal().id(), lock);
        if (change.principal() != null && subjects.isEmpty()) {
            require(change.action() == Action.INSPECT, "PRINCIPAL_DISABLED_OR_UNKNOWN");
            findings.add("PRINCIPAL_DISABLED_OR_UNKNOWN");
        }

        List<Asset> assets = describeAssets(devices, channels, target.channelId(), findings);
        List<Registration> generations = describeGenerations(parents, children, target.channelId(), findings);
        if (inventory) {
            reportMissingRegistrations(assets, generations, findings);
        }
        List<AclRuleRow> rules = acl.listSite(site);
        List<Rule> visible = rules.stream()
            .filter(rule -> relevant(rule, change, generations)).map(EventMaintenanceManager::displayRule).toList();
        boolean menu = store.hasEventMenu();
        findings.add(menu ? "MENU_PRESENT" : "MENU_PENDING");
        if (inventory && store.hasLegacyIdStrategy(site, deviceId)) {
            findings.add("GB_ID1_REQUIRES_VERIFIED_ADAPTER");
        }
        if (change.scope() == ScopeType.SITE || visible.stream().anyMatch(row -> "SITE".equals(row.scope()))) {
            findings.add("SITE_INCLUDES_HISTORY_AND_FUTURE_REGISTRATIONS");
        }
        View view = new View(assets, generations, visible, access(site, subjects, rules, menu), findings);
        return new Snapshot(view, devices, channels, parents, children, rules, subjects);
    }

    private static List<Asset> describeAssets(List<Device> devices, List<Channel> channels,
                                               String selectedChannel, List<String> findings) {
        Map<String, List<Channel>> byDevice = new LinkedHashMap<>();
        for (Channel channel : channels) {
            byDevice.computeIfAbsent(channel.deviceId(), key -> new ArrayList<>()).add(channel);
            if (channel.ambiguous() && (selectedChannel == null || selectedChannel.equals(channel.channelId()))) {
                findings.add("AMBIGUOUS_CHANNEL:" + channel.deviceId() + "/" + channel.channelId());
            }
        }
        List<Asset> result = new ArrayList<>();
        for (Device device : devices) {
            String protocol = EventAssetIdentity.protocol(device.type());
            if (protocol == null) {
                findings.add("UNKNOWN_PROTOCOL:" + device.deviceId());
            }
            List<Channel> owned = byDevice.getOrDefault(device.deviceId(), List.of());
            byDevice.remove(device.deviceId());
            String version = EventRegistrationIdentityManager.fingerprint(Long.toString(device.id()), device.deviceId(),
                device.updatedAt(), endpoint(device), JSON.toJSONString(owned));
            result.add(new Asset(device.id(), device.deviceId(), protocol, version, owned.stream()
                .map(Channel::channelId).filter(id -> selectedChannel == null || selectedChannel.equals(id)).toList()));
        }
        byDevice.values().stream().flatMap(List::stream)
            .filter(ch -> selectedChannel == null || selectedChannel.equals(ch.channelId()))
            .forEach(ch -> findings.add("ORPHAN_CHANNEL:" + ch.deviceId() + "/" + ch.channelId()));
        return result;
    }

    private static void reportMissingRegistrations(List<Asset> assets, List<Registration> registrations,
                                                    List<String> findings) {
        Map<String, Registration> parents = new HashMap<>();
        Map<String, Set<String>> channels = new HashMap<>();
        for (Registration row : registrations) {
            if (!"ACTIVE".equals(row.status())) {
                continue;
            }
            if (row.channelId() == null) {
                if (parents.putIfAbsent(row.deviceId(), row) != null) {
                    findings.add("AMBIGUOUS_DEVICE:" + row.deviceId());
                }
            } else {
                channels.computeIfAbsent(row.registrationId(), key -> new HashSet<>()).add(row.channelId());
            }
        }
        for (Asset asset : assets) {
            Registration parent = parents.get(asset.deviceId());
            if (parent == null || !parent.protocol().equals(asset.protocol())) {
                findings.add("DEVICE_NOT_REGISTERED:" + asset.deviceId());
                continue;
            }
            Set<String> bound = channels.getOrDefault(parent.registrationId(), Set.of());
            asset.channels().stream().filter(id -> !bound.contains(id))
                .forEach(id -> findings.add("CHANNEL_NOT_REGISTERED:" + asset.deviceId() + "/" + id));
        }
    }

    private static String endpoint(Device device) {
        return EventAssetIdentity.deviceFingerprint(EventAssetIdentity.protocol(device.type()), device.type(),
            device.ip(), device.port(), device.serverIp(), device.extend());
    }

    private static List<Registration> describeGenerations(List<DeviceRegistrationRow> parents,
                                                           List<ChannelRegistrationRow> children, String selectedChannel,
                                                           List<String> findings) {
        Map<String, DeviceRegistrationRow> byId = new LinkedHashMap<>();
        List<Registration> rows = new ArrayList<>();
        for (DeviceRegistrationRow parent : parents) {
            byId.put(parent.registrationId(), parent);
            rows.add(displayRegistration(parent, null));
            if (parent.timeZone() == null && "ACTIVE".equals(parent.status())) {
                findings.add("ZONE_UNKNOWN:" + parent.registrationId());
            }
        }
        for (ChannelRegistrationRow child : children) {
            if (selectedChannel != null && !selectedChannel.equals(child.channelId())) {
                continue;
            }
            DeviceRegistrationRow parent = byId.get(child.registrationId());
            if (parent == null || !parent.protocol().equals(child.protocol()) || !parent.deviceId().equals(child.deviceId())) {
                findings.add("BROKEN_CHANNEL_REGISTRATION:" + child.channelRegistrationId());
            } else {
                rows.add(displayRegistration(parent, child));
            }
        }
        return rows;
    }

    private static Registration displayRegistration(DeviceRegistrationRow parent, ChannelRegistrationRow channel) {
        ResolvedEventSource source = EventRegistrationIdentityManager.toResolvedSource(parent, channel);
        return new Registration(source.protocol(), source.deviceId(), source.channelId(), source.registrationId(),
            source.channelRegistrationId(), source.authVersion(), source.status().name(), parent.timeZone());
    }

    private static boolean relevant(AclRuleRow row, Change change, List<Registration> generations) {
        if (change.scope() != null) {
            return row.principalType().equals(change.principal().type().name())
                && row.principalId() == change.principal().id() && row.scopeType().equals(change.scope().name())
                && Objects.equals(row.registrationId(), change.target().registrationId())
                && Objects.equals(row.channelRegistrationId(), change.target().channelRegistrationId());
        }
        if (change.target().deviceId() == null || "SITE".equals(row.scopeType())) {
            return true;
        }
        return generations.stream().anyMatch(g -> row.registrationId().equals(g.registrationId())
            && Objects.equals(g.channelRegistrationId(), row.channelRegistrationId()));
    }

    private static Rule displayRule(AclRuleRow row) {
        return new Rule(row.aclId(), row.principalType(), row.principalId(), row.scopeType(), row.registrationId(),
            row.channelRegistrationId(), row.effect(), row.updatedAt());
    }

    private static List<Access> access(String site, List<Subject> subjects, List<AclRuleRow> rules, boolean menu) {
        List<Access> projections = new ArrayList<>();
        for (Subject subject : subjects) {
            List<AclRuleRow> applicable = rules.stream().filter(rule -> "ROLE".equals(rule.principalType())
                ? subject.enabledRoles().contains(rule.principalId())
                : "USER".equals(subject.type()) && subject.id() == rule.principalId()).toList();
            var scope = EventResourceAclManager.scopeForRules(site, applicable);
            projections.add(new Access(subject.type(), subject.id(), subject.enabledRoles(), menu && subject.menu(),
                subject.functional(), scope.mode().name(), scope.allowedRegistrations().stream().sorted().toList(),
                scope.allowedChannels().stream().map(c -> c.registrationId() + "/" + c.channelRegistrationId()).sorted().toList(),
                scope.deniedRegistrations().stream().sorted().toList(),
                scope.deniedChannels().stream().map(c -> c.registrationId() + "/" + c.channelRegistrationId()).sorted().toList()));
        }
        return projections;
    }

    private Result applyRule(String site, Change change, Snapshot current, boolean write, String expectedVersion) {
        Target target = change.target();
        var who = change.principal();
        boolean revoke = change.action() == Action.REVOKE;
        require(revoke || change.action() == Action.GRANT, "INVALID_ACTION");
        var effect = revoke ? change.expectedRule().effect() : change.effect();
        EventResourceAclManager.validateRule(who.type(), who.id(), site, change.scope(), target.registrationId(),
            target.channelRegistrationId(), effect);
        if (change.scope() != ScopeType.SITE) {
            exact(target, write);
        }
        AclRuleRow existing = current.rules().stream()
            .filter(rule -> relevant(rule, change, current.view().registrations())).findFirst().orElse(null);
        var expected = change.expectedRule();
        if (expected != null) {
            require(existing != null && existing.aclId().equals(expected.aclId())
                && existing.effect().equals(expected.effect().name()) && existing.updatedAt().equals(expected.updatedAt()),
                "RULE_VERSION_CHANGED");
        } else {
            require(!revoke && (existing == null || existing.effect().equals(effect.name())), "RULE_VERSION_REQUIRED");
        }
        if (!revoke && existing != null && existing.effect().equals(effect.name())) {
            return new Result(current.view(), current.view(), List.of());
        }

        if (write) {
            require(version(current.view()).equals(expectedVersion), "PREVIEW_CHANGED");
            if (revoke) {
                require(EventResourceAclManager.revoke(acl, existing), "RULE_VERSION_CHANGED");
            } else {
                EventResourceAclManager.grant(acl, clock, who.type(), who.id(), site, change.scope(),
                    target.registrationId(), target.channelRegistrationId(), effect, existing);
            }
        }
        List<String> actions = List.of(revoke ? "REVOKE" : existing == null ? "ADD_RULE" : "CHANGE_EFFECT");
        List<AclRuleRow> projected = new ArrayList<>(current.rules());
        projected.remove(existing);
        List<Rule> projectedRules = new ArrayList<>();
        if (!revoke) {
            var row = new AclRuleRow(existing == null ? null : existing.aclId(), who.type().name(), who.id(), site,
                change.scope().name(), target.registrationId(), target.channelRegistrationId(), effect.name(), null, null);
            projected.add(row);
            projectedRules.add(displayRule(row));
        }
        View before = current.view();
        View after = new View(before.assets(), before.registrations(), projectedRules,
            access(site, current.subjects(), projected, !before.findings().contains("MENU_PENDING")), before.findings());
        if (write) {
            View actual = read(site, change, false).view();
            require(actual.access().equals(after.access()) && (revoke ? actual.rules().isEmpty()
                : actual.rules().size() == 1 && actual.rules().get(0).effect().equals(effect.name())), "RULE_READBACK_FAILED");
            after = actual;
        }
        return new Result(before, after, actions);
    }

    private ResolvedEventSource exact(Target target, boolean write) {
        var resolved = write ? identities.resolveEventSourceForUpdate(target.deviceId(), target.channelId(),
            target.registrationId(), target.channelRegistrationId())
            : identities.resolveEventSource(target.deviceId(), target.channelId(),
                target.registrationId(), target.channelRegistrationId());
        ResolvedEventSource source = resolved.orElseThrow(() -> new Rejected("REGISTRATION_MISMATCH"));
        require(source.authVersion() == target.authVersion(), "AUTH_VERSION_CHANGED");
        require(target.historical() == (source.status() != RegistrationStatus.ACTIVE), "GENERATION_MISMATCH");
        return source;
    }

    private Result applyRegistration(String site, Change change, Snapshot current, boolean write, String expectedVersion) {
        Target target = change.target();
        require(current.devices().size() == 1 && current.devices().get(0).deviceId().equals(target.deviceId()),
            "ASSET_MISSING_OR_AMBIGUOUS");
        Device device = current.devices().get(0);
        Asset asset = current.view().assets().get(0);
        require(asset.protocol() != null, "UNKNOWN_PROTOCOL");
        if (change.assetVersion() != null) {
            require(asset.assetVersion().equals(change.assetVersion()), "ASSET_VERSION_CHANGED");
        }
        var parents = current.parents().stream().filter(p -> "ACTIVE".equals(p.status())).toList();
        require(parents.size() <= 1 && (parents.isEmpty() || asset.protocol().equals(parents.get(0).protocol())),
            "ASSET_OWNERSHIP_CONFLICT");
        var parent = parents.isEmpty() ? null : parents.get(0);
        if (change.action() == Action.RECONCILE) {
            return reconcile(site, change, current, device, asset, parent, write, expectedVersion);
        }
        require(parent != null && parent.registrationId().equals(target.registrationId()) && !target.historical(),
            "ACTIVE_REGISTRATION_REQUIRED");
        var source = exact(target, write);
        if (write) {
            require(version(current.view()).equals(expectedVersion), "PREVIEW_CHANGED");
        }
        String fingerprint = endpoint(device);
        List<String> changes = new ArrayList<>();
        ZoneId zone = null;
        if (change.zone() != null) {
            require(ZoneId.getAvailableZoneIds().contains(change.zone()), "INVALID_IANA_ZONE");
            zone = ZoneId.of(change.zone());
        }
        if (change.action() == Action.SET_ZONE) {
            require(target.channelId() == null && zone != null, "DEVICE_ZONE_REQUIRED");
            require(Objects.equals(parent.timeZone(), "NONE".equals(change.expectedZone()) ? null : change.expectedZone()),
                "ZONE_CHANGED");
            require(parent.endpointFingerprint().equals(fingerprint), "ENDPOINT_CONFLICT");
            if (change.zone().equals(parent.timeZone())) {
                return new Result(current.view(), current.view(), List.of());
            }
            changes.add(parent.timeZone() == null ? "FREEZE_ZONE" : "ROTATE_ZONE");
            if (write) {
                identities.freezeDeviceTimeZone(parent.registrationId(), zone);
            }
        } else if (change.action() == Action.ROTATE && target.channelId() != null) {
            require(parent.endpointFingerprint().equals(fingerprint), "ENDPOINT_CONFLICT");
            requireUniqueChannel(current, target.channelId());
            changes.add("ROTATE_CHANNEL:" + target.channelId());
            changes.add("CHECK_NEW_CHANNEL_GRANTS");
            if (write) {
                identities.rotateChannel(source, EventAssetIdentity.channelFingerprint(device.deviceId(), target.channelId()));
            }
        } else {
            require(change.action() == Action.ROTATE, "INVALID_ACTION");
            changes.add("ROTATE_DEVICE");
            if (write) {
                identities.rotateDeviceRegistration(asset.protocol(), device.deviceId(), fingerprint, zone)
                    .orElseThrow(() -> new Rejected("ACTIVE_REGISTRATION_REQUIRED"));
            }
        }
        if (target.channelId() == null && (change.action() == Action.ROTATE || parent.timeZone() != null)) {
            changes.add("CHECK_NEW_DEVICE_AND_CHANNEL_GRANTS");
            asset.channels().forEach(id -> changes.add("CONFIRM_CHANNEL_OWNERSHIP:" + id));
        }
        return new Result(current.view(), write ? read(site, change, false).view() : null, changes);
    }

    private Result reconcile(String site, Change change, Snapshot current, Device device, Asset asset,
                             DeviceRegistrationRow parent, boolean write, String expectedVersion) {
        require(EventRegistrationIdentityManager.PROTOCOL_GB28181.equals(asset.protocol()), "NOT_GB_ASSET");
        String fingerprint = endpoint(device);
        require(parent == null || parent.endpointFingerprint().equals(fingerprint), "ENDPOINT_CONFLICT");
        List<String> changes = new ArrayList<>();
        changes.add(parent == null ? "ADD_DEVICE" : "REUSE_DEVICE");
        List<String> missing = new ArrayList<>();
        for (String id : change.confirmedChannels()) {
            requireUniqueChannel(current, id);
            String channelFp = EventAssetIdentity.channelFingerprint(device.deviceId(), id);
            var child = current.children().stream().filter(row -> "ACTIVE".equals(row.status())
                && row.channelId().equals(id)).findFirst().orElse(null);
            if (child == null) {
                missing.add(id);
                changes.add("ADD_CHANNEL:" + id);
            } else {
                require(parent != null && child.registrationId().equals(parent.registrationId())
                    && child.protocol().equals(parent.protocol()) && child.channelFingerprint().equals(channelFp),
                    "CHANNEL_CONFLICT");
                changes.add("REUSE_CHANNEL:" + id);
            }
        }
        if (write && (parent == null || !missing.isEmpty())) {
            require(version(current.view()).equals(expectedVersion), "PREVIEW_CHANGED");
            identities.addMissingGbRegistrations(device.deviceId(),
                parent == null ? null : parent.registrationId(), fingerprint, missing);
        }
        return new Result(current.view(), write ? read(site, change, false).view() : null, changes);
    }

    private static void requireUniqueChannel(Snapshot current, String id) {
        List<Channel> matches = current.channels().stream().filter(channel -> id.equals(channel.channelId())).toList();
        require(matches.size() == 1 && !matches.get(0).ambiguous(), "CHANNEL_MISSING_OR_AMBIGUOUS");
    }
}
