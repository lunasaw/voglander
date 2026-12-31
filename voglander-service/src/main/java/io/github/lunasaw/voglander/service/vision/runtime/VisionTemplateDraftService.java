package io.github.lunasaw.voglander.service.vision.runtime;

import static io.github.lunasaw.voglander.service.vision.runtime.VisionTemplateService.conflict;

import java.math.BigDecimal;
import java.util.List;
import java.util.UUID;
import java.util.function.Supplier;

import com.alibaba.fastjson2.JSON;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import io.github.lunasaw.voglander.common.enums.vision.VisionStableErrorCode;
import io.github.lunasaw.voglander.common.exception.ServiceException;
import io.github.lunasaw.voglander.common.exception.ServiceExceptionEnum;
import io.github.lunasaw.voglander.manager.manager.vision.runtime.VisionOrchestrationManager;
import io.github.lunasaw.voglander.manager.manager.vision.runtime.VisionOrchestrationManager.Contract;
import io.github.lunasaw.voglander.manager.manager.vision.runtime.VisionTemplateDraftManager;
import io.github.lunasaw.voglander.manager.manager.vision.runtime.VisionTemplateDraftManager.Draft;
import io.github.lunasaw.voglander.manager.manager.vision.runtime.VisionTemplateDraftManager.Publication;
import io.github.lunasaw.voglander.manager.manager.vision.runtime.VisionTemplateManager;
import io.github.lunasaw.voglander.service.idempotency.IdempotencyKeyValidator;
import io.github.lunasaw.voglander.service.vision.orchestration.CanonicalJsonHasher;
import io.github.lunasaw.voglander.service.vision.orchestration.CompiledExecutionPlan;
import io.github.lunasaw.voglander.service.vision.runtime.VisionTemplateTrial.Trial;
import lombok.RequiredArgsConstructor;

/** The manager owns each CAS. Compilation, artifact checks and trial execution run outside its write transactions. */
@Service
@RequiredArgsConstructor
@ConditionalOnProperty(name = "voglander.vision-runtime.enabled", havingValue = "true")
public class VisionTemplateDraftService {
    private final VisionTemplateService access;
    private final VisionTemplateManager templates;
    private final VisionTemplateDraftManager drafts;
    private final VisionOrchestrationManager orchestrations;
    private final VisionReleaseService releases;
    private final VisionTemplateTrial trials;

    public record Detail(String draftId, String templateId, String sourceReleaseId, String mode, String templateName,
                         int revision, int version, String state, BigDecimal confidenceMin, String pluginVersion,
                         Trial trial, String publishedReleaseId) { }
    public record Version(String releaseId, String templateId, String templateName, int revision, boolean current,
                          BigDecimal confidenceMin, String pluginVersion) { }
    public record DraftCanvas(String draftId, String templateName, int version, String state, VisionTemplateCanvas canvas) { }
    public record ReleaseCanvas(String releaseId, String templateName, int revision, VisionTemplateCanvas canvas) { }
    public record Page(List<Detail> items, long total, List<Version> versions) { }

    @Transactional(readOnly = true)
    public Page list(long actor, int page, int size) {
        access.requireAdmin(actor);
        var result = drafts.list(actor, page, size);
        var versions = templates.catalog(actor).stream().map(row -> new Version(row.releaseId(), row.templateId(),
            row.templateName(), row.revision(), row.current(), VisionTemplateGraph.settings(row.graphJson()).confidenceMin(),
            VisionTemplateGraph.PLUGIN_VERSION)).toList();
        return new Page(result.items().stream().map(VisionTemplateDraftService::detail).toList(), result.total(), versions);
    }

    public Detail copy(long actor, String sourceId, String mode, String key) {
        access.requireAdmin(actor);
        String digest = CanonicalJsonHasher.sha256(IdempotencyKeyValidator.validateRequired(key));
        var source = orchestrations.published(sourceId);
        if (source == null || !sourceId.equals(source.releaseId()) || !templates.released(sourceId)) throw missing();
        boolean copy = "COPY".equals(mode);
        var id = copy ? "vtpl_" + UUID.randomUUID().toString().replace("-", "") : source.orchestrationId();
        var settings = VisionTemplateGraph.settings(source.graph());
        var canvas = publishedCanvas(source, null);
        var graph = canvas.graph(id, copy ? 1 : source.revision() + 1, settings.name(), settings.confidenceMin());
        // The manager checks replay before checking that the source is still current.
        return detail(drafts.copy(actor, sourceId, mode, digest, graph));
    }

    public Detail get(long actor, String id) {
        return detail(requireDraft(actor, id));
    }

    public Detail save(long actor, String id, int expected, String name, BigDecimal confidence) {
        Draft draft = editable(actor, id, expected);
        var canvas = VisionTemplateCanvas.read(draft.graphJson(), draft.layoutJson()).withDetector(confidence);
        return detail(drafts.save(actor, id, expected, canvas.graph(draft.templateId(), draft.revision(), name, confidence)));
    }

    public DraftCanvas canvas(long actor, String id) {
        var draft = requireDraft(actor, id);
        return readStoredCanvas(() -> canvas(draft));
    }

    public DraftCanvas saveCanvas(long actor, String id, int expected, String name, VisionTemplateCanvas canvas) {
        var draft = editable(actor, id, expected);
        var previous = VisionTemplateGraph.settings(draft.graphJson());
        var graph = canvas.graph(draft.templateId(), draft.revision(), name, previous.confidenceMin());
        return canvas(drafts.saveCanvas(actor, id, expected, graph, canvas.layout()));
    }

    private static DraftCanvas canvas(Draft draft) {
        var settings = VisionTemplateGraph.settings(draft.graphJson());
        return new DraftCanvas(draft.draftId(), settings.name(), draft.version(), draft.state(),
            VisionTemplateCanvas.read(draft.graphJson(), draft.layoutJson()));
    }

    @Transactional(readOnly = true)
    public ReleaseCanvas releaseCanvas(long actor, String id) {
        access.requireAdmin(actor);
        var source = orchestrations.published(id);
        if (source == null || !id.equals(source.releaseId()) || !templates.released(id)) throw missing();
        var layout = drafts.layoutForRelease(actor, id);
        return readStoredCanvas(() -> {
            var canvas = publishedCanvas(source, layout);
            return new ReleaseCanvas(id, VisionTemplateGraph.settings(source.graph()).name(), source.revision(), canvas);
        });
    }

    // Restrict this mapping to stored graph decoding after authorization and lookup.
    private static <T> T readStoredCanvas(Supplier<T> decode) {
        try {
            return decode.get();
        } catch (ServiceException failure) {
            if (failure.getCode() != ServiceExceptionEnum.TASK_STATE_CONFLICT.getCode()) throw failure;
            throw new VisionRuntimeException(VisionStableErrorCode.ORCHESTRATION_GRAPH_INVALID);
        }
    }

    private static VisionTemplateCanvas publishedCanvas(VisionOrchestrationManager.Release release, String layout) {
        var canvas = VisionTemplateCanvas.read(release.graph(), layout);
        if (!canvas.complete() || !CanonicalJsonHasher.sha256(release.graph()).equals(release.graphSha256())) throw conflict();
        return canvas;
    }

    public Detail validate(long actor, String id, int expected) {
        var checked = check(editable(actor, id, expected));
        return detail(drafts.recordValidation(actor, id, expected, checked.digest()));
    }

    public Detail trial(long actor, String id, int expected) {
        Draft draft = editable(actor, id, expected);
        if (!"VALIDATED".equals(draft.state())) throw conflict();
        var checked = recheck(draft);
        var result = trials.run(id, checked.plan(), checked.modelSha(), () -> {
            var current = editable(actor, id, expected);
            if (!draft.equals(current)) throw conflict();
        });
        recheck(draft);
        var proof = trials.proof(id, expected + 1, checked.digest(), result);
        return detail(drafts.recordTrial(actor, id, expected, checked.digest(), JSON.toJSONString(result),
            proof, result.passed()));
    }

    public Detail publish(long actor, String id, int expected) {
        var draft = requireDraft(actor, id);
        if ("PUBLISHED".equals(draft.state()) && expected == draft.version() - 1) return detail(draft);
        if (draft.version() != expected || !"TESTED".equals(draft.state())) throw conflict();
        var checked = recheck(draft);
        var result = JSON.parseObject(draft.trialJson(), Trial.class);
        var plan = checked.plan();
        if (result == null || !result.passed() || !plan.graphSha256().equals(result.graphSha256())
            || !checked.modelSha().equals(result.modelSha256())) throw conflict();
        var proof = trials.proof(id, expected, checked.digest(), result);
        if (!proof.equals(draft.trialDigest())) throw conflict();
        var publication = new Publication(plan.normalizedGraphJson(), plan.graphSha256(), plan.planJson(),
            plan.planSha256(), checked.contract(), checked.digest(), proof);
        return detail(drafts.publish(actor, id, expected, publication));
    }

    private record Checked(CompiledExecutionPlan plan, Contract contract, String modelSha, String digest) { }

    private Checked recheck(Draft draft) {
        var checked = check(draft);
        if (!checked.digest().equals(draft.validationDigest())) throw conflict();
        return checked;
    }

    private Checked check(Draft draft) {
        var plan = VisionTemplateGraph.compile(draft.templateId(), draft.revision(), draft.graphJson());
        var contract = releases.contract(plan);
        if (!orchestrations.matches(contract)) throw conflict();
        var model = JSON.parseObject(contract.capabilities()).getString("modelAssetSha256");
        // The contract digest includes the trusted instance, worker bundle, runtime profile, manifest and model.
        String digest = CanonicalJsonHasher.sha256(plan.graphSha256() + ":" + plan.planSha256() + ":" + contract.digest());
        return new Checked(plan, contract, model, digest);
    }

    private Draft requireDraft(long actor, String id) {
        access.requireAdmin(actor);
        var draft = drafts.get(actor, id);
        if (draft == null || !id.equals(draft.draftId())) throw missing();
        return draft;
    }

    private Draft editable(long actor, String id, int expected) {
        var draft = requireDraft(actor, id);
        if (draft.version() != expected || "PUBLISHED".equals(draft.state())) throw conflict();
        return draft;
    }

    private static Detail detail(Draft draft) {
        var settings = VisionTemplateGraph.settings(draft.graphJson());
        var result = draft.trialJson() == null ? null : JSON.parseObject(draft.trialJson(), Trial.class);
        return new Detail(draft.draftId(), draft.templateId(), draft.sourceReleaseId(), draft.mode(), settings.name(),
            draft.revision(), draft.version(), draft.state(), settings.confidenceMin(), VisionTemplateGraph.PLUGIN_VERSION,
            result, draft.publishedReleaseId());
    }

    private static ServiceException missing() {
        return new ServiceException(ServiceExceptionEnum.TASK_NOT_FOUND);
    }
}
