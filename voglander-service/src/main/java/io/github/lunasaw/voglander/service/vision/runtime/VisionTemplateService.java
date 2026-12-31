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

/** Enabled site administrators manage all published versions. Other accounts need version-specific grants. */
@Service
@RequiredArgsConstructor
@ConditionalOnProperty(name = "voglander.vision-runtime.enabled", havingValue = "true")
public class VisionTemplateService implements VisionPipelineMenuAccess, VisionPipelineReviewAccess {
    public static final String NAME = "人员出现检测";
    private final VisionTemplateManager templates;
    private final UserManager users;
    private final VisionReleaseService releases;

    public record Template(String releaseId, String templateName, boolean canUse, boolean canReview) { }
    public record Catalog(boolean canManage, List<Template> items) { }

    @Override
    public boolean canEnter(long actorId) {
        if (!templates.enabled(actorId)) return false;
        return actorId == 1 || !visible(actorId).isEmpty();
    }

    @Override
    public boolean canReview(long actorId, String taskId) {
        return actorId > 0 && taskId != null && taskId.matches("btask_vp_[a-f0-9]{32}")
            && templates.canReview(actorId, taskId);
    }

    public Catalog list(long actor) {
        requireEnabled(actor);
        return new Catalog(actor == 1, visible(actor));
    }

    private List<Template> visible(long actor) {
        var versions = templates.catalog(actor);
        boolean administrator = actor == 1;
        boolean capture = !administrator && versions.stream().anyMatch(row -> row.canUse()) && hasCapturePermissions(actor);
        // A historical use grant still admits its owner to existing tasks, but never creates a new task.
        return versions.stream()
            .filter(row -> administrator || row.canReview() || (row.canUse() && capture))
            .map(row -> new Template(row.releaseId(),
                displayName(row.templateId(), row.templateName(), row.revision()) + (row.current() ? "" : "（历史）"),
                row.current() && (administrator || (row.canUse() && capture)), administrator || row.canReview()))
            .toList();
    }

    public static String displayName(String id, String name, int revision) {
        return VisionTemplateGraph.OFFICIAL.equals(id) && revision == 1 ? NAME : name + " v" + revision;
    }

    @Transactional
    public Template publish(long actor) {
        boolean exists = templates.lockForPublication();
        requireAdmin(actor);
        String release;
        String name = NAME;
        if (exists) {
            release = templates.published();
            if (release == null) throw conflict();
            var current = releases.requirePublished(release);
            var settings = VisionTemplateGraph.settings(current.graph());
            var expected = current.revision() == 1 ? new OrchestrationCompiler().compile(VisionTemplateGraph.BUILTIN)
                : VisionTemplateGraph.compile(VisionTemplateGraph.OFFICIAL, current.revision(), current.graph());
            releases.resolve(release, expected.graphSha256(), expected.planSha256());
            name = displayName(current.orchestrationId(), settings.name(), current.revision());
        } else {
            release = releases.publish(actor, 0, VisionTemplateGraph.BUILTIN).releaseId();
        }
        return new Template(release, name, true, true);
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
        requireCurrent(release);
        if (actor != 1 && (!templates.rights(actor, release).canUse() || !hasCapturePermissions(actor))) {
            throw denied();
        }
        var cameras = templates.cameras(actor, release);
        // An upgrade followed by a historical grant can change the rows during this lookup.
        requireCurrent(release);
        return cameras;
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

    void requireCurrent(String release) {
        if (!templates.selectable(release)) throw denied();
    }

    void requireAdmin(long actor) {
        if (actor != 1 || !templates.enabled(actor)) throw denied();
    }

    private void requirePublished(String release) {
        if (!templates.released(release)) throw new ServiceException(ServiceExceptionEnum.TASK_NOT_FOUND);
    }

    static ServiceException denied() {
        return new ServiceException(ServiceExceptionEnum.TASK_PERMISSION_DENIED);
    }

    static ServiceException conflict() {
        return new ServiceException(ServiceExceptionEnum.TASK_STATE_CONFLICT);
    }
}
