package io.github.lunasaw.voglander.web.api.onvif;

import com.fasterxml.jackson.annotation.JsonFormat;
import io.github.lunasaw.voglander.manager.manager.OnvifNetworkSettingsManager;
import io.github.lunasaw.voglander.manager.manager.OnvifNetworkSettingsManager.RevisionConflict;
import io.github.lunasaw.voglander.manager.manager.OnvifNetworkSettingsManager.StorageUnavailable;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.TreeSet;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

@Component
public class OnvifNetworkSettings {
    private static final int MAX_RANGES = 32;
    private final OnvifNetworkSettingsManager settings;
    private final List<String> deployment;
    private final List<OnvifNetwork.Subnet> ceiling;
    private final boolean deploymentDiscovery;

    public OnvifNetworkSettings(OnvifNetworkSettingsManager settings,
        @Value("${voglander.onvif.allowed-subnets:}") String ranges,
        @Value("${voglander.onvif.discovery-enabled:false}") boolean discovery) {
        this.settings = settings;
        this.deployment = Arrays.stream(ranges.split(",")).map(String::strip).filter(s -> !s.isEmpty()).toList();
        this.ceiling = deployment.stream().map(OnvifNetwork.Subnet::parse).toList();
        this.deploymentDiscovery = discovery && !deployment.isEmpty();
    }

    public record Policy(List<String> allowedSubnets, boolean discoveryEnabled, long version,
        boolean usingDeploymentDefaults, boolean limitToDeploymentSubnets, @JsonFormat(shape = JsonFormat.Shape.STRING) Instant updatedAt) {}

    Policy read() {
        try {
            var value = settings.read();
            if (value.isEmpty()) return new Policy(deployment, deploymentDiscovery, 0, true, !ceiling.isEmpty(), null);
            var saved = value.get();
            // A later, stricter deployment ceiling cannot be bypassed by a previously saved row.
            var effective = validate(saved.ranges(), false).stream()
                .filter(cidr -> withinCeiling(OnvifNetwork.Subnet.parse(cidr))).toList();
            return new Policy(effective, saved.discovery() && !effective.isEmpty(), saved.version(),
                false, !ceiling.isEmpty(), saved.updatedAt());
        } catch (StorageUnavailable | IllegalArgumentException exception) {
            throw unavailable();
        }
    }

    Policy save(List<String> ranges, boolean discovery, long expected) {
        if (expected < 0 || expected == Long.MAX_VALUE) throw invalid();
        final List<String> checked;
        try {
            checked = validate(ranges, true);
        } catch (IllegalArgumentException exception) {
            throw invalid();
        }
        if (discovery && checked.isEmpty()) throw invalid();
        try {
            var saved = settings.save(checked, discovery, expected);
            return new Policy(checked, discovery, saved.version(), false, !ceiling.isEmpty(), saved.updatedAt());
        } catch (RevisionConflict exception) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "ONVIF 网络设置已变更，请刷新");
        } catch (StorageUnavailable exception) {
            throw unavailable();
        }
    }

    private List<String> validate(List<String> ranges, boolean enforceCeiling) {
        if (ranges == null || ranges.size() > MAX_RANGES) throw new IllegalArgumentException();
        var normalized = new TreeSet<String>();
        for (String raw : ranges) {
            if (raw == null || raw.length() > 18 || !raw.matches("[0-9.]+/(2[4-9]|3[0-2])")) throw new IllegalArgumentException();
            var subnet = OnvifNetwork.Subnet.parse(raw);
            String address = raw.substring(0, raw.indexOf('/'));
            long base = subnet.start();
            if (OnvifNetwork.Subnet.address(address) != base || !isPrivate(base)
                || (enforceCeiling && !withinCeiling(subnet)) || !normalized.add(raw)) throw new IllegalArgumentException();
        }
        return List.copyOf(normalized);
    }

    private boolean withinCeiling(OnvifNetwork.Subnet subnet) {
        return ceiling.isEmpty() || ceiling.stream().anyMatch(outer ->
            (subnet.start() & outer.mask()) == outer.start() && (subnet.mask() & outer.mask()) == outer.mask());
    }

    private static boolean isPrivate(long address) {
        return (address >>> 24) == 10 || (address >>> 20) == 0xac1 || (address >>> 16) == 0xc0a8;
    }

    private static ResponseStatusException invalid() {
        return new ResponseStatusException(HttpStatus.BAD_REQUEST, "仅允许最多 32 条规范的私有 IPv4 /24–/32 网段，不得超出部署限制；启用发现须先设置网段");
    }

    private static ResponseStatusException unavailable() {
        return new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "ONVIF 网络设置暂不可用");
    }
}
