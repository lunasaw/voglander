package io.github.lunasaw.voglander.web.api.orchestration;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import io.github.lunasaw.voglander.common.domain.AjaxResult;
import io.github.lunasaw.voglander.common.enums.DeviceAgreementEnum;
import io.github.lunasaw.voglander.manager.cluster.RegionalMediaPlanner;
import io.github.lunasaw.voglander.manager.cluster.RegionalMediaStore;
import io.github.lunasaw.voglander.manager.cluster.RegionalMediaAdmissions;
import io.github.lunasaw.voglander.manager.cluster.RegionalMediaTopology;
import io.github.lunasaw.voglander.manager.cluster.RegionalMediaPlanner.*;
import io.github.lunasaw.voglander.manager.domaon.qo.MediaNodeQuery;
import io.github.lunasaw.voglander.manager.manager.CascadeChannelManager;
import io.github.lunasaw.voglander.manager.manager.CascadePlatformManager;
import io.github.lunasaw.voglander.manager.manager.DeviceManager;
import io.github.lunasaw.voglander.manager.manager.MediaNodeManager;
import io.github.lunasaw.voglander.manager.manager.MediaSessionManager;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/media-orchestration")
@RequiredArgsConstructor
public class RegionalMediaController {
    private final RegionalMediaProperties policy;
    private final DeviceManager devices;
    private final CascadePlatformManager platforms;
    private final CascadeChannelManager bindings;
    private final MediaNodeManager nodes;
    private final MediaSessionManager sessions;
    private final RegionalMediaStore store;
    private final RegionalMediaAdmissions admissions;
    private final RegionalMediaPlanner planner = new RegionalMediaPlanner();

    @GetMapping("/status")
    public AjaxResult<Status> status() {
        var topology = store.read();
        return AjaxResult.success(new Status(policy.isPreviewEnabled() || topology.isPresent(), topology.isEmpty(),
            topology.map(RegionalMediaTopology::dispatchEnabled).orElse(false)));
    }

    @GetMapping("/topology")
    public AjaxResult<RegionalMediaTopology> topology() {
        return store.read().map(AjaxResult::success).orElseGet(() -> AjaxResult.error(503, "区域调度存储未迁移"));
    }

    @PutMapping("/topology")
    public AjaxResult<RegionalMediaTopology> replace(@RequestBody RegionalMediaTopology proposal,
        @RequestAttribute("orchestrationActor") String operator) {
        var current = store.read();
        if (current.isEmpty()) return AjaxResult.error(503, "区域调度存储未迁移");
        if (proposal.revision() != current.orElseThrow().revision()) return AjaxResult.error(409, "区域调度策略已变更，请刷新后重试");
        try {
            proposal.validate();
            for (var entry : proposal.nodes().entrySet()) {
                if (nodes.getDTOByServerId(entry.getKey()) == null
                    && !Objects.equals(current.orElseThrow().nodes().get(entry.getKey()), entry.getValue())) {
                    return AjaxResult.error(400, "只能选择已注册的媒体节点：" + entry.getKey());
                }
            }
            return AjaxResult.success(store.replace(proposal, operator));
        } catch (IllegalArgumentException ex) {
            return AjaxResult.error(400, ex.getMessage());
        } catch (IllegalStateException ex) {
            return AjaxResult.error(409, ex.getMessage());
        }
    }

    @GetMapping("/node-options")
    public AjaxResult<List<NodeOption>> nodeOptions() {
        var registered = nodes.listMediaNodeDTO(MediaNodeQuery.all());
        return AjaxResult.success(registered.stream().filter(node -> validId(node.getServerId()))
            .map(node -> new NodeOption(node.getServerId(),
                node.getName() == null || node.getName().isBlank() ? node.getServerId() : node.getName()))
            .distinct().sorted(java.util.Comparator.comparing(NodeOption::id)).toList());
    }

    @PutMapping("/region-tags")
    public AjaxResult<RegionalMediaTopology> replaceRegionTags(@RequestBody RegionTagUpdate update,
        @RequestAttribute("orchestrationActor") String operator) {
        if (update.revision() == null || update.revision() < 0) return AjaxResult.error(400, "缺少有效的区域标签修订号");
        if (store.read().isEmpty()) return AjaxResult.error(503, "区域调度存储未迁移");
        try {
            return AjaxResult.success(store.replaceRegionTags(update.revision(), update.regionTags(), operator));
        } catch (IllegalArgumentException ex) {
            return AjaxResult.error(400, ex.getMessage());
        } catch (IllegalStateException ex) {
            return AjaxResult.error(409, ex.getMessage());
        }
    }

    public record NodeOption(String id, String name) {}
    public record RegionTagUpdate(Long revision, Map<String, RegionalMediaTopology.RegionTag> regionTags) {}

    @GetMapping("/allocations")
    public AjaxResult<List<RegionalMediaStore.Allocation>> allocations(@RequestParam(defaultValue="50") int limit) {
        return store.read().isEmpty() ? AjaxResult.error(503, "区域调度存储未迁移") : AjaxResult.success(store.allocations(limit));
    }

    @GetMapping("/audit")
    public AjaxResult<List<RegionalMediaStore.Audit>> audit(@RequestParam(defaultValue="50") int limit) {
        return store.read().isEmpty() ? AjaxResult.error(503, "区域调度存储未迁移") : AjaxResult.success(store.audit(limit));
    }

    @GetMapping("/plan")
    public AjaxResult<Plan> plan(@RequestParam String deviceId, @RequestParam(required = false) String platformId,
        @RequestParam(required = false) String channelId) {
        var persisted = store.read().filter(p -> p.revision() != 0);
        if (!policy.isPreviewEnabled() && persisted.isEmpty() && store.read().isEmpty())
            return AjaxResult.error(503, "区域路由预演未启用");
        if (!validId(deviceId) || (platformId != null && (!validId(platformId) || !validId(channelId)))) {
            return AjaxResult.error(400, "设备或级联通道标识无效");
        }
        if (persisted.isEmpty() && policy.getNodes().size() > 128) return AjaxResult.error(503, "预演节点配置超出限制");
        var device = devices.getDtoByDeviceId(deviceId);
        if (device == null) return AjaxResult.error(404, "设备不存在");
        var type = DeviceAgreementEnum.getByType(device.getType());
        if (type == null) return AjaxResult.error(422, "该设备尚无媒体接入方式");
        Operation ingress = type == DeviceAgreementEnum.ONVIF_IPC ? Operation.ONVIF_PULL : Operation.GB_RECEIVE;
        Integer registerState = null;
        if (platformId != null) {
            var platform = platforms.getByPlatformId(platformId);
            var binding = bindings.getByPlatformAndChannel(platformId, channelId);
            if (platform == null || binding == null || !Objects.equals(deviceId, binding.getLocalDeviceId())) {
                return AjaxResult.error(404, "没有对应的级联通道绑定");
            }
            registerState = platform.getRegisterStatus();
        }

        var required = platformId == null ? Set.of(ingress) : Set.of(ingress, Operation.GB_SEND);
        if (persisted.isPresent()) {
            var topology = persisted.orElseThrow();
            var preview = admissions.preview(topology, deviceId, required, store.counts());
            return AjaxResult.success(new Plan(deviceId, topology.deviceRegions().get(deviceId), platformId,
                registerState, required, preview.candidates(), preview.decision(), true));
        }

        var snapshots = new ArrayList<Node>();
        for (var entry : policy.getNodes().entrySet().stream().sorted(java.util.Map.Entry.comparingByKey()).toList()) {
            var item = entry.getValue();
            if (item == null || !validId(entry.getKey()) || !validId(item.region())
                || item.capacity() == null || item.capacity() < 1 || item.operations() == null) {
                return AjaxResult.error(503, "媒体节点策略配置无效");
            }
            var node = nodes.getDTOByServerId(entry.getKey());
            Health health = node == null || !Boolean.TRUE.equals(node.getEnabled()) ? Health.UNAVAILABLE
                : item.draining() ? Health.DRAINING
                : node.getStatus() == null ? Health.UNKNOWN
                : node.getStatus() == 1 ? Health.READY : Health.UNAVAILABLE;
            // Database count is an observation, not an atomic capacity reservation or ZLM-wide stream count.
            int active = health == Health.READY ? sessions.countActiveSessionsByNode(entry.getKey()) : 0;
            snapshots.add(new Node(entry.getKey(), item.region(), health, active, item.capacity(), item.operations()));
        }
        String region = policy.getDeviceRegions().get(deviceId);
        List<String> fallbacks = region == null ? List.of() : policy.getFallbacks().getOrDefault(region, List.of());
        var result = planner.decide(new Request(region, fallbacks, required), snapshots);
        return AjaxResult.success(new Plan(deviceId, region, platformId, registerState, required, List.copyOf(snapshots), result, true));
    }

    private static boolean validId(String id) {
        return id != null && id.matches("[A-Za-z0-9_-]{1,80}");
    }

    public record Status(boolean enabled, boolean readOnly, boolean dispatchEnabled) {}
    public record Plan(String deviceId, String homeRegion, String platformId, Integer registrationStatus,
        Set<Operation> required, List<Node> candidates, Decision decision, boolean readOnly) {}
}
