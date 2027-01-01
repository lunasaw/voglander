package io.github.lunasaw.voglander.service.vision.runtime;

import java.util.Optional;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONObject;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;

import io.github.lunasaw.voglander.common.enums.vision.VisionStableErrorCode;
import io.github.lunasaw.voglander.manager.manager.vision.runtime.VisionOrchestrationManager;
import io.github.lunasaw.voglander.manager.manager.vision.runtime.VisionOrchestrationManager.Contract;
import io.github.lunasaw.voglander.manager.manager.vision.runtime.VisionOrchestrationManager.Release;
import io.github.lunasaw.voglander.service.vision.orchestration.CanonicalJsonHasher;
import io.github.lunasaw.voglander.service.vision.orchestration.CompiledExecutionPlan;
import io.github.lunasaw.voglander.service.vision.orchestration.NodeKind;
import io.github.lunasaw.voglander.service.vision.orchestration.OrchestrationCompiler;
import io.github.lunasaw.voglander.service.vision.orchestration.OrchestrationErrorCode;
import io.github.lunasaw.voglander.service.vision.orchestration.OrchestrationValidationException;
import io.github.lunasaw.voglander.service.vision.orchestration.PluginFlowCompiler;
import io.github.lunasaw.voglander.service.vision.orchestration.PluginFlowValidationException;
import io.github.lunasaw.voglander.service.vision.python.TrustedPythonPluginCatalog;
import lombok.RequiredArgsConstructor;

/** Internal control plane. Only the server's trusted catalog can supply artifact pins. */
@Service
@RequiredArgsConstructor
@ConditionalOnProperty(name = "voglander.vision-runtime.enabled", havingValue = "true")
public class VisionReleaseService implements VisionOrchestrationReleaseResolver {
    static final String SITE = "default";
    private final VisionOrchestrationManager manager;
    private final Optional<TrustedPythonPluginCatalog> catalog;
    private final OrchestrationCompiler compiler = new OrchestrationCompiler();

    public Release publish(long actorId, int expectedRevision, String graphJson) {
        var plan = compiler.compile(graphJson);
        var graph = JSON.parseObject(plan.normalizedGraphJson());
        if (actorId < 1 || expectedRevision < 0 || graph.getIntValue("revision") != expectedRevision + 1) {
            throw new VisionRuntimeException(VisionStableErrorCode.ORCHESTRATION_GRAPH_INVALID);
        }
        try {
            return manager.publish(String.valueOf(actorId), graph.getString("id"), expectedRevision,
                plan.normalizedGraphJson(), plan.graphSha256(), plan.planJson(), plan.planSha256(), contract(plan));
        } catch (VisionOrchestrationManager.RevisionConflict conflict) {
            throw new OrchestrationValidationException(OrchestrationErrorCode.ORCHESTRATION_RELEASE_CAS_CONFLICT,
                "orchestration release revision changed");
        } catch (VisionOrchestrationManager.ContractConflict conflict) {
            throw new VisionRuntimeException(VisionStableErrorCode.VISION_PLUGIN_PIN_INVALID);
        }
    }

    @Override
    public CompiledExecutionPlan resolve(String releaseId, String graphSha256, String planSha256) {
        var release = requirePublished(releaseId);
        if (!release.graphSha256().equals(graphSha256) || !release.planSha256().equals(planSha256)) {
            throw new VisionRuntimeException(VisionStableErrorCode.ORCHESTRATION_PLAN_HASH_MISMATCH);
        }
        return verify(release).plan();
    }

    record Binding(Release release, CompiledExecutionPlan plan, Contract contract) { }

    Binding authorized(String releaseId, String owner, String device, String channel) {
        var release = requirePublished(releaseId);
        if (!manager.mayUse(release, owner, device, channel)) {
            throw new VisionRuntimeException(VisionStableErrorCode.VISION_TASK_BLOCKED);
        }
        return verify(release);
    }

    Release requirePublished(String releaseId) {
        var release = manager.published(releaseId);
        if (release == null) throw new VisionRuntimeException(VisionStableErrorCode.ORCHESTRATION_RELEASE_NOT_FOUND);
        return release;
    }

    private Binding verify(Release release) {
        var plan = compiler.compile(release.graph());
        if (!plan.graphSha256().equals(release.graphSha256()) || !plan.planSha256().equals(release.planSha256())
            || !plan.planJson().equals(release.plan())) {
            throw new VisionRuntimeException(VisionStableErrorCode.ORCHESTRATION_PLAN_HASH_MISMATCH);
        }
        var contract = contract(plan);
        if (!manager.matches(contract)) throw new VisionRuntimeException(VisionStableErrorCode.VISION_PLUGIN_PIN_INVALID);
        return new Binding(release, plan, contract);
    }

    /** Rebuild from the immutable design, never from a submitted plan or the latest template. */
    CompiledExecutionPlan verifyFlow(Release release, String owner, String releaseId) {
        if (release == null || !owner.equals(release.owner()) || !releaseId.equals(release.releaseId())
            || release.revision() != 1 || release.orchestrationId() == null
            || !release.orchestrationId().startsWith("vflow_")) {
            throw new VisionRuntimeException(VisionStableErrorCode.ORCHESTRATION_RELEASE_NOT_FOUND);
        }
        CompiledExecutionPlan plan;
        try {
            plan = new PluginFlowCompiler().compile(release.graph());
        } catch (PluginFlowValidationException failure) {
            throw new VisionRuntimeException(VisionStableErrorCode.ORCHESTRATION_GRAPH_INVALID);
        }
        if (!plan.normalizedGraphJson().equals(release.graph()) || !plan.graphSha256().equals(release.graphSha256())
            || !plan.planJson().equals(release.plan()) || !plan.planSha256().equals(release.planSha256())) {
            throw new VisionRuntimeException(VisionStableErrorCode.ORCHESTRATION_PLAN_HASH_MISMATCH);
        }
        return plan;
    }

    JSONObject flowPins(CompiledExecutionPlan plan) {
        if (plan.nodes().stream().noneMatch(node -> node.kind() == NodeKind.YOLO_PERSON)) return new JSONObject();
        var plugin = catalog.flatMap(c -> c.findByInstanceId(PluginFlowCompiler.PYTHON_INSTANCE))
            .filter(item -> PluginFlowCompiler.PYTHON_INSTANCE.equals(item.pin().pluginInstanceId()))
            .orElseThrow(() -> new VisionRuntimeException(VisionStableErrorCode.VISION_PLUGIN_PIN_INVALID));
        return JSON.parseObject(contract(plan, plugin).capabilities());
    }

    Contract contract(CompiledExecutionPlan plan) {
        var plugin = catalog.flatMap(c -> c.findByInstanceId("yolo-person-default"))
            .orElseThrow(() -> new VisionRuntimeException(VisionStableErrorCode.VISION_PLUGIN_PIN_INVALID));
        return contract(plan, plugin);
    }

    private Contract contract(CompiledExecutionPlan plan, TrustedPythonPluginCatalog.TrustedPlugin plugin) {
        var pin = plugin.pin();
        for (var node : plan.nodes()) {
            var declared = node.plugin();
            boolean python = node.kind() == NodeKind.YOLO_PERSON;
            if (!node.kind().defaultPluginId().equals(declared.id()) || !"1.0.0".equals(declared.version())
                || (python && (!declared.id().equals(pin.pluginId()) || !declared.version().equals(pin.version())))
                || (declared.profile() != null && !(python && pin.profile().equals(declared.profile())))) {
                throw new VisionRuntimeException(VisionStableErrorCode.VISION_PLUGIN_PIN_INVALID);
            }
        }
        String pins = CanonicalJsonHasher.canonicalize(JSONObject.of(
            "pluginId", pin.pluginId(), "instanceId", pin.pluginInstanceId(), "version", pin.version(),
            "profile", pin.profile(), "manifestSha256", plugin.manifestSha256(), "bundleSha256", pin.bundleSha256(),
            "modelAssetId", pin.modelAssetId(), "modelAssetSha256", pin.modelAssetSha256()).toJSONString());
        String ports = JSONObject.of("input", "image", "output", "result").toJSONString();
        return new Contract(CanonicalJsonHasher.sha256(SITE + ":" + pin.pluginId() + ":" + pin.version()),
            SITE, pin.pluginId(), pin.version(), plugin.manifestSha256(), ports, pins,
            CanonicalJsonHasher.sha256(ports + "\n" + pins));
    }
}
