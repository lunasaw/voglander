package io.github.lunasaw.voglander.web.api.vision.plugin.events;

import io.github.lunasaw.voglander.common.constant.task.TaskConstant;
import io.github.lunasaw.voglander.manager.domaon.dto.UserDTO;
import io.github.lunasaw.voglander.service.vision.plugin.events.VisionPluginEventReader;

import java.sql.SQLException;
import java.util.Optional;
import java.util.regex.Pattern;

/** Internal discovery only. Event and evidence reads still authorize their own requests. */
final class VisionPlanExecutionScope {
    private static final Pattern PLAN = Pattern.compile("vplan_[a-f0-9]{32}");

    record Assignment(String site, String plan, long owner, String task, String execution, long revision) {}

    interface CurrentAssignments {
        /** Read the server-created committed current assignment. Held or superseded rows are ineligible.
         * A changed assignment must have a new revision. Each call must observe current committed state. */
        Optional<Assignment> current(String site, String plan, long owner) throws SQLException;
    }

    private final String site;
    private final CurrentAssignments assignments;
    private final VisionPluginTaskEventAccess nativeAccess;

    VisionPlanExecutionScope(String site, CurrentAssignments assignments, VisionPluginTaskEventAccess nativeAccess) {
        this.site = site;
        this.assignments = assignments;
        this.nativeAccess = nativeAccess;
    }

    Optional<VisionPluginTaskEventAccess.AuthorizedTask> resolve(UserDTO actor, String plan) {
        if (assignments == null || actor == null || actor.getId() == null || actor.getId() < 1
            || !Integer.valueOf(1).equals(actor.getStatus()) || actor.getPermissions() == null
            || !actor.getPermissions().contains(TaskConstant.PERMISSION_QUERY)
            || plan == null || !PLAN.matcher(plan).matches()) return Optional.empty();

        long owner = actor.getId();
        try {
            var initial = assignments.current(site, plan, owner);
            if (initial.isEmpty()) return Optional.empty();
            var row = initial.get();
            if (!site.equals(row.site()) || !plan.equals(row.plan()) || owner != row.owner() || row.revision() < 1
                || !VisionPluginEventReader.validId(row.task()) || row.task().startsWith("vplan_")
                || !VisionPluginEventReader.validId(row.execution())) return Optional.empty();

            var authorized = nativeAccess.authorize(actor, row.task())
                .filter(scope -> site.equals(scope.site()) && row.task().equals(scope.task()));
            if (authorized.isEmpty()) return Optional.empty();
            return initial.equals(assignments.current(site, plan, owner)) ? authorized : Optional.empty();
        } catch (SQLException unavailable) {
            return Optional.empty();
        }
    }
}
