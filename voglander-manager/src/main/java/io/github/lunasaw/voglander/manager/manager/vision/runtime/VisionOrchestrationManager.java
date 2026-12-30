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
        if (!"builtin-person-presence".equals(release.orchestrationId())) return release.owner().equals(owner);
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
        LocalDateTime now = LocalDateTime.now();
        String releaseId = "vrel_" + UUID.randomUUID().toString().replace("-", "");
        try {
            if (expected == 0 && orchestrations.createDraft(id, owner, now) != 1) throw new RevisionConflict();
            if (orchestrations.publish(id, owner, expected, releaseId, now) != 1) throw new RevisionConflict();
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
            revisions.insert(row);
            return release(owner, row);
        } catch (DuplicateKeyException race) {
            throw new RevisionConflict();
        }
    }

    public Release published(String releaseId) {
        var row = revisions.selectById(releaseId);
        if (row == null || !"PUBLISHED".equals(row.getState()) || row.getRevokedAt() != null) return null;
        var root = orchestrations.selectById(row.getOrchestrationId());
        if (root == null || !"ACTIVE".equals(root.getState()) || !"USER".equals(root.getOwnerType())) return null;
        return release(root.getOwnerId(), row);
    }

    public boolean matches(Contract contract) {
        var row = contracts.selectById(contract.id());
        return row != null && contract.site().equals(row.getSiteKey())
            && contract.pluginId().equals(row.getPluginId()) && contract.version().equals(row.getPluginVersion())
            && contract.manifestSha256().equals(row.getManifestSha256()) && contract.digest().equals(row.getContractSha256())
            && contract.capabilities().equals(row.getCapabilitiesJson()) && contract.ports().equals(row.getPortsJson())
            && "PYTHON".equals(row.getExecutorType()) && "yolo.person".equals(row.getEntrypoint());
    }

    private void storeContract(Contract contract, LocalDateTime now) {
        if (contracts.selectById(contract.id()) != null) {
            if (!matches(contract)) throw new ContractConflict();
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
        contracts.insert(row);
    }

    private static Release release(String owner, VisionOrchestrationRevisionDO row) {
        return new Release(owner, row.getOrchestrationId(), row.getRevisionId(), row.getRevisionNo(),
            row.getGraphJson(), row.getGraphSha256(), row.getCompiledPlanJson(), row.getPlanSha256());
    }
}
