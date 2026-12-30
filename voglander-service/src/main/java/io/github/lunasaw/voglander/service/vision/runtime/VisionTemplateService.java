package io.github.lunasaw.voglander.service.vision.runtime;

import java.util.List;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import io.github.lunasaw.voglander.common.constant.vision.VisionPipelinePermissions;
import io.github.lunasaw.voglander.common.exception.ServiceException;
import io.github.lunasaw.voglander.common.exception.ServiceExceptionEnum;
import io.github.lunasaw.voglander.manager.manager.UserManager;
import io.github.lunasaw.voglander.manager.manager.vision.runtime.VisionTemplateManager;
import io.github.lunasaw.voglander.manager.manager.vision.runtime.VisionTemplateManager.Camera;
import io.github.lunasaw.voglander.manager.manager.vision.runtime.VisionTemplateManager.Grant;
import io.github.lunasaw.voglander.service.vision.orchestration.OrchestrationCompiler;
import lombok.RequiredArgsConstructor;

/** One server-owned graph. The enabled site administrator has full access. Other users need channel grants. */
@Service
@RequiredArgsConstructor
@ConditionalOnProperty(name = "voglander.vision-runtime.enabled", havingValue = "true")
public class VisionTemplateService implements VisionPipelineMenuAccess, VisionPipelineReviewAccess {
    public static final String NAME = "人员出现检测";
    private static final String GRAPH = """
        {"apiVersion":"voglander.vision.orchestration.v1","id":"builtin-person-presence","revision":1,
         "displayName":"人员出现检测","entryNode":"snap","exitNodes":["publishEvent"],
         "nodes":[{"id":"snap","kind":"zlm.getSnap"},{"id":"asset","kind":"image.asset.store"},
                  {"id":"person","kind":"yolo.person"},{"id":"publishEvent","kind":"event.reporter"}],
         "edges":[{"from":"snap","to":"asset","fromPort":"frame","toPort":"frame"},
                  {"from":"asset","to":"person","fromPort":"image","toPort":"image"},
                  {"from":"person","to":"publishEvent","fromPort":"result","toPort":"result"}]}
        """;
    private final VisionTemplateManager templates;
    private final UserManager users;
    private final VisionReleaseService releases;

    public record Template(String releaseId, boolean canUse, boolean canReview) { }
    public record Catalog(boolean canManage, List<Template> items) { }

    @Override
    public boolean canEnter(long actorId) {
        if (!templates.enabled(actorId)) return false;
        if (actorId == 1) return true;
        String release = templates.published();
        if (release == null) return false;
        var rights = templates.rights(actorId, release);
        return rights.canReview() || (rights.canUse() && hasCapturePermissions(actorId));
    }

    @Override
    public boolean canReview(long actorId, String taskId) {
        return actorId > 0 && taskId != null && taskId.matches("btask_vp_[a-f0-9]{32}")
            && templates.canReview(actorId, taskId);
    }

    public Catalog list(long actor) {
        requireEnabled(actor);
        String release = templates.published();
        if (release == null) return new Catalog(actor == 1, List.of());
        var template = template(actor, release);
        return new Catalog(actor == 1, actor == 1 || template.canUse() || template.canReview()
            ? List.of(template) : List.of());
    }

    @Transactional
    public Template publish(long actor) {
        boolean exists = templates.lockForPublication();
        requireAdmin(actor);
        String release;
        if (exists) {
            release = templates.published();
            if (release == null) throw conflict();
            var expected = new OrchestrationCompiler().compile(GRAPH);
            releases.resolve(release, expected.graphSha256(), expected.planSha256());
        } else {
            release = releases.publish(actor, 0, GRAPH).releaseId();
        }
        return template(actor, release);
    }

    public List<Grant> grants(long actor, String release) {
        requireAdmin(actor);
        requirePublished(release);
        return templates.grants(release);
    }

    @Transactional
    public Grant assign(long actor, String release, Grant grant) {
        templates.lock();
        requireAdmin(actor);
        requirePublished(release);
        // Stale assignments must remain removable even after deleting the account or camera.
        if ((grant.canUse() || grant.canReview()) && (!templates.enabled(grant.userId())
            || templates.camera(grant.deviceId(), grant.channelId()) == null)) {
            throw new ServiceException(ServiceExceptionEnum.TASK_NOT_FOUND);
        }
        templates.replace(actor, release, grant);
        return grant;
    }

    public List<Camera> channels(long actor, String release) {
        requireEnabled(actor);
        if (!release.equals(templates.published()) || !template(actor, release).canUse()) throw denied();
        return templates.cameras(actor, release);
    }

    boolean hasCapturePermissions(long actor) {
        if (actor == 1) return templates.enabled(actor);
        return VisionPipelinePermissions.REQUIRED.stream().allMatch(code -> users.hasEnabledUserGrant(actor, code));
    }

    String requireUse(long actor, String release, String device, String channel) {
        String grant = templates.useGrant(actor, release, device, channel);
        if (grant == null) throw denied();
        if (actor == 1 ? templates.camera(device, channel) == null : !hasCapturePermissions(actor)) throw denied();
        return grant;
    }

    void requireOnline(String device, String channel) {
        var source = templates.camera(device, channel);
        if (source == null || !source.online()) throw conflict();
    }

    void requireEnabled(long actor) {
        if (!templates.enabled(actor)) throw denied();
    }

    private Template template(long actor, String release) {
        if (actor == 1) return new Template(release, true, true);
        var rights = templates.rights(actor, release);
        return new Template(release, rights.canUse() && hasCapturePermissions(actor), rights.canReview());
    }

    private void requireAdmin(long actor) {
        if (actor != 1 || !templates.enabled(actor)) throw denied();
    }

    private void requirePublished(String release) {
        if (!release.equals(templates.published())) throw new ServiceException(ServiceExceptionEnum.TASK_NOT_FOUND);
    }

    static ServiceException denied() {
        return new ServiceException(ServiceExceptionEnum.TASK_PERMISSION_DENIED);
    }

    static ServiceException conflict() {
        return new ServiceException(ServiceExceptionEnum.TASK_STATE_CONFLICT);
    }
}
