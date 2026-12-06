package io.github.lunasaw.voglander.web.api.orchestration;

import java.util.List;
import java.util.Map;
import java.util.Set;
import io.github.lunasaw.voglander.manager.cluster.RegionalMediaPlanner.Operation;
import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

@Data
@Component
@ConfigurationProperties("voglander.media-orchestration")
public class RegionalMediaProperties {
    private boolean previewEnabled;
    private Map<String, String> deviceRegions = Map.of();
    private Map<String, List<String>> fallbacks = Map.of();
    private Map<String, NodePolicy> nodes = Map.of();

    public record NodePolicy(String region, Integer capacity, boolean draining, Set<Operation> operations) {}
}
