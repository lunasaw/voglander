package io.github.lunasaw.voglander.manager.manager.vision.runtime;

import java.time.LocalDateTime;
import java.util.UUID;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import io.github.lunasaw.voglander.repository.entity.vision.VisionOrchestrationRevisionDO;
import io.github.lunasaw.voglander.repository.entity.vision.VisionPluginContractDO;
import io.github.lunasaw.voglander.repository.mapper.vision.VisionOrchestrationMapper;
import io.github.lunasaw.voglander.repository.mapper.vision.VisionOrchestrationRevisionMapper;
import io.github.lunasaw.voglander.repository.mapper.vision.VisionPluginContractMapper;
import io.github.lunasaw.voglander.repository.mapper.vision.VisionTemplateMapper;
import lombok.RequiredArgsConstructor;

/** One transaction publishes the immutable plan, contract and revision pointer. */
@Service
@RequiredArgsConstructor
@ConditionalOnProperty(name = "voglander.vision-runtime.enabled", havingValue = "true")
public class VisionOrchestrationManager {
    private final VisionOrchestrationMapper orchestrations;
    private final VisionOrchestrationRevisionMapper revisions;
    private final VisionPluginContractMapper contracts;
    private final VisionTemplateMapper templates;

    public boolean mayUse(Release release, String owner, String device, String channel) {
        if (!templates.managed(release.orchestrationId())) return release.owner().equals(owner);
        return "1".equals(release.owner()) && owner != null && owner.matches("[1-9][0-9]{0,17}")
            && templates.useGrant(Long.parseLong(owner), release.releaseId(), device, channel) != null;
    }

    public record Contract(String id, String site, String pluginId, String version, String manifestSha256,
                           String ports, String capabilities, String digest) { }

    public record Release(String owner, String orchestrationId, String releaseId, int revision,
                          String graph, String graphSha256, String plan, String planSha256) { }

    public static final class RevisionConflict extends RuntimeException { }
    public static final class ContractConflict extends RuntimeException { }

    @Transactional
    public Release publish(String owner, String id, int expected, String graph, String graphSha,
        String plan, String planSha, Contract contract) {
        return publish(owner, id, expected, graph, graphSha, plan, planSha, contract, null);
    }

    // Called only in the draft publication transaction. A copy enters the catalog at revision one.
    Release publishTemplate(String id, int revision, String source, VisionTemplateDraftManager.Publication content) {
        return publish("1", id, revision - 1, content.graphJson(), content.graphSha256(), content.planJson(),
            content.planSha256(), content.contract(), source);
    }

    private Release publish(String owner, String id, int expected, String graph, String graphSha,
        String plan, String planSha, Contract contract, String source) {
        LocalDateTime now = LocalDateTime.now();
        String releaseId = "vrel_" + UUID.randomUUID().toString().replace("-", "");
        try {
            if (source == null) {
                if (expected == 0 && orchestrations.createDraft(id, owner, now) != 1) throw new RevisionConflict();
                if (orchestrations.publish(id, owner, expected, releaseId, now) != 1) throw new RevisionConflict();
            } else {
                String name = VisionTemplateManager.templateName(graph);
                int written = expected == 0 ? orchestrations.publishCopy(id, name, releaseId, now)
                    : orchestrations.upgrade(id, name, expected, source, releaseId, now);
                if (written != 1) throw new RevisionConflict();
            }
            storeContract(contract, now);
            var row = new VisionOrchestrationRevisionDO();
            row.setRevisionId(releaseId);
            row.setOrchestrationId(id);
            row.setRevisionNo(expected + 1);
            row.setState("PUBLISHED");
            row.setGraphJson(graph);
            row.setGraphSha256(graphSha);
            row.setCompiledPlanJson(plan);
            row.setPlanSha256(planSha);
            row.setCreatedBy(owner);
            row.setCreatedAt(now);
            row.setPublishedAt(now);
            if (revisions.insert(row) != 1) throw new IllegalStateException("Release not persisted");
            return release(owner, row);
        } catch (DuplicateKeyException race) {
            throw new RevisionConflict();
        }
    }

    public Release published(String releaseId) {
        var row = revisions.published(releaseId);
        return row == null ? null : new Release(row.owner(), row.templateId(), row.releaseId(), row.revision(),
            row.graph(), row.graphSha(), row.plan(), row.planSha());
    }

    public boolean matches(Contract contract) {
        return matches(contract, contracts.pin(contract.id()));
    }

    private static boolean matches(Contract contract, VisionPluginContractMapper.Pin row) {
        return row != null && contract.site().equals(row.site())
            && contract.pluginId().equals(row.pluginId()) && contract.version().equals(row.version())
            && contract.manifestSha256().equals(row.manifestSha256()) && contract.digest().equals(row.digest())
            && contract.capabilities().equals(row.capabilities()) && contract.ports().equals(row.ports())
            && "PYTHON".equals(row.executor()) && "yolo.person".equals(row.entrypoint());
    }

    private void storeContract(Contract contract, LocalDateTime now) {
        var existing = contracts.pin(contract.id());
        if (existing != null) {
            if (!matches(contract, existing)) throw new ContractConflict();
            return;
        }
        var row = new VisionPluginContractDO();
        row.setContractId(contract.id());
        row.setSiteKey(contract.site());
        row.setPluginId(contract.pluginId());
        row.setPluginVersion(contract.version());
        row.setManifestSha256(contract.manifestSha256());
        row.setExecutorType("PYTHON");
        row.setEntrypoint("yolo.person");
        row.setPortsJson(contract.ports());
        row.setCapabilitiesJson(contract.capabilities());
        row.setContractSha256(contract.digest());
        row.setCreatedAt(now);
        if (contracts.insert(row) != 1) throw new IllegalStateException("Contract not persisted");
    }

    private static Release release(String owner, VisionOrchestrationRevisionDO row) {
        return new Release(owner, row.getOrchestrationId(), row.getRevisionId(), row.getRevisionNo(),
            row.getGraphJson(), row.getGraphSha256(), row.getCompiledPlanJson(), row.getPlanSha256());
    }
}
