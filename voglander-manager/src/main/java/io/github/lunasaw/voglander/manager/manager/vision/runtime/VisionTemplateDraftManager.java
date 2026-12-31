package io.github.lunasaw.voglander.manager.manager.vision.runtime;

import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;

import com.alibaba.fastjson2.JSON;
import io.github.lunasaw.voglander.common.exception.ServiceException;
import io.github.lunasaw.voglander.common.exception.ServiceExceptionEnum;
import io.github.lunasaw.voglander.repository.mapper.vision.VisionTemplateDraftMapper;
import io.github.lunasaw.voglander.repository.mapper.vision.VisionTemplateDraftMapper.Row;
import io.github.lunasaw.voglander.repository.mapper.vision.VisionTemplateMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** Draft writes are small transactions. No model execution, sample reads or compilation under the lock. */
@Service
@RequiredArgsConstructor
@ConditionalOnProperty(name = "voglander.vision-runtime.enabled", havingValue = "true")
public class VisionTemplateDraftManager {
    private final VisionTemplateDraftMapper drafts;
    private final VisionTemplateMapper templates;
    private final VisionOrchestrationManager orchestrations;

    public record Draft(String draftId, String templateId, String sourceReleaseId, String mode,
                        int revision, int version, String state, String graphJson, String validationDigest,
                        String trialJson, String trialDigest, String publishedReleaseId, String layoutJson) { }
    public record Page(List<Draft> items, long total) { }
    public record Publication(String graphJson, String graphSha256, String planJson, String planSha256,
                              VisionOrchestrationManager.Contract contract, String validationDigest, String trialDigest) { }

    @Transactional
    public Draft copy(long actor, String sourceReleaseId, String mode, String requestDigest, String graphJson) {
        lock(actor);
        var source = templates.version(sourceReleaseId);
        if (source == null) throw new ServiceException(ServiceExceptionEnum.TASK_NOT_FOUND);
        var prior = drafts.replay(actor, requestDigest);
        if (prior != null) {
            if (!prior.sourceReleaseId().equals(sourceReleaseId) || !prior.mode().equals(mode)) throw conflict();
            return draft(prior);
        }
        if (!source.current()) throw conflict();
        var graph = JSON.parseObject(graphJson);
        String templateId = graph.getString("id");
        int revision = graph.getIntValue("revision");
        if ("COPY".equals(mode)) {
            if (templateId == null || !templateId.matches("[A-Za-z0-9_-]{1,96}") || revision != 1
                || VisionTemplateMapper.OFFICIAL.equals(templateId) || drafts.occupied(templateId) != 0) throw conflict();
        } else if (!"UPGRADE".equals(mode) || !source.templateId().equals(templateId)
            || revision != source.revision() + 1L) {
            throw conflict();
        }
        String id = "vdraft_" + UUID.randomUUID().toString().replace("-", "");
        int written = drafts.create(actor, id, requestDigest, templateId, sourceReleaseId, mode, revision,
            graphJson, LocalDateTime.now());
        String layout = drafts.layoutForRelease(sourceReleaseId);
        if (written == 1 && layout != null && drafts.insertLayout(id, layout) != 1) throw conflict();
        return result(actor, id, written);
    }

    public String layoutForRelease(long actor, String release) {
        requireAdmin(actor);
        return drafts.layoutForRelease(release);
    }

    public Draft get(long actor, String draftId) {
        requireAdmin(actor);
        var row = drafts.get(actor, draftId);
        return row == null ? null : draft(row);
    }

    @Transactional(readOnly = true)
    public Page list(long actor, int pageNum, int pageSize) {
        requireAdmin(actor);
        if (pageNum < 1 || pageSize < 1 || pageSize > 100) throw new ServiceException(ServiceExceptionEnum.PARAM_ERROR);
        long total = drafts.count(actor);
        long offset = (pageNum - 1L) * pageSize;
        if (offset >= total) return new Page(List.of(), total);
        return new Page(drafts.page(actor, offset, pageSize).stream()
            .map(VisionTemplateDraftManager::draft).toList(), total);
    }

    @Transactional
    public Draft save(long actor, String draftId, int expectedVersion, String graphJson) {
        return saveCanvas(actor, draftId, expectedVersion, graphJson, null);
    }

    /** Serialize both representations under the same owner/version CAS. A scalar edit preserves the layout. */
    @Transactional
    public Draft saveCanvas(long actor, String draftId, int expectedVersion, String graphJson, String layout) {
        var row = editable(actor, draftId, expectedVersion);
        var graph = JSON.parseObject(graphJson);
        if (!row.templateId().equals(graph.getString("id")) || row.revision() != graph.getIntValue("revision")) {
            throw conflict();
        }
        int written = drafts.save(actor, draftId, expectedVersion, graphJson, LocalDateTime.now());
        if (written == 1 && layout != null && !layout.equals(row.layoutJson())) {
            int changed = row.layoutJson() == null ? drafts.insertLayout(draftId, layout) : drafts.updateLayout(draftId, layout);
            if (changed != 1) throw conflict();
        }
        return result(actor, draftId, written);
    }

    @Transactional
    public Draft recordValidation(long actor, String draftId, int expectedVersion, String validationDigest) {
        editable(actor, draftId, expectedVersion);
        requireDigest(validationDigest);
        return result(actor, draftId, drafts.validate(actor, draftId, expectedVersion, validationDigest, LocalDateTime.now()));
    }

    @Transactional
    public Draft recordTrial(long actor, String draftId, int expectedVersion, String validationDigest,
        String trialJson, String trialDigest, boolean passed) {
        var row = editable(actor, draftId, expectedVersion);
        requireDigest(trialDigest);
        if (!"VALIDATED".equals(row.state()) || !row.validationDigest().equals(validationDigest)
            || !Boolean.valueOf(passed).equals(JSON.parseObject(trialJson).get("passed"))) throw conflict();
        return result(actor, draftId, drafts.trial(actor, draftId, expectedVersion, validationDigest, trialJson,
            trialDigest, passed ? "TESTED" : "TRIAL_FAILED", LocalDateTime.now()));
    }

    @Transactional
    public Draft publish(long actor, String draftId, int expectedVersion, Publication publication) {
        lock(actor);
        var row = required(actor, draftId);
        if ("PUBLISHED".equals(row.state()) && expectedVersion == row.version() - 1) return draft(row);
        if (row.version() != expectedVersion || expectedVersion == Integer.MAX_VALUE || !"TESTED".equals(row.state())
            || !row.graphJson().equals(publication.graphJson())
            || !row.validationDigest().equals(publication.validationDigest())
            || !row.trialDigest().equals(publication.trialDigest())) throw conflict();
        try {
            // A copy has its own target. Only an upgrade must still be based on the current release.
            var release = orchestrations.publishTemplate(row.templateId(), row.revision(), row.sourceReleaseId(), publication);
            return result(actor, draftId, drafts.publish(actor, draftId, expectedVersion, row.validationDigest(),
                row.trialDigest(), release.releaseId(), LocalDateTime.now()));
        } catch (VisionOrchestrationManager.RevisionConflict | VisionOrchestrationManager.ContractConflict changed) {
            throw conflict();
        }
    }

    private Row editable(long actor, String id, int expectedVersion) {
        lock(actor);
        var row = required(actor, id);
        if (row.version() != expectedVersion || expectedVersion == Integer.MAX_VALUE || row.publishedReleaseId() != null) {
            throw conflict();
        }
        return row;
    }

    private void lock(long actor) {
        // Same lock order as initial installation, then the common lock used by grants and task creation.
        templates.lockPublisher();
        templates.reserveWriter();
        templates.lockTemplate();
        requireAdmin(actor);
    }

    private void requireAdmin(long actor) {
        if (actor != 1 || templates.enabled(actor) != 1) throw new ServiceException(ServiceExceptionEnum.TASK_PERMISSION_DENIED);
    }

    private static void requireDigest(String value) {
        if (value == null || !value.matches("[a-f0-9]{64}")) throw conflict();
    }

    private Row required(long actor, String id) {
        var row = drafts.get(actor, id);
        if (row == null) throw new ServiceException(ServiceExceptionEnum.TASK_NOT_FOUND);
        return row;
    }

    private Draft result(long actor, String id, int written) {
        if (written != 1) throw conflict();
        return draft(required(actor, id));
    }

    private static Draft draft(Row row) {
        return new Draft(row.draftId(), row.templateId(), row.sourceReleaseId(), row.mode(), row.revision(), row.version(),
            row.state(), row.graphJson(), row.validationDigest(), row.trialJson(), row.trialDigest(), row.publishedReleaseId(),
            row.layoutJson());
    }

    private static ServiceException conflict() {
        return new ServiceException(ServiceExceptionEnum.TASK_STATE_CONFLICT);
    }
}
