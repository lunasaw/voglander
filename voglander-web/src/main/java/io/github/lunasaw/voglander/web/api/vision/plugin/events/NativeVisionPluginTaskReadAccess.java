package io.github.lunasaw.voglander.web.api.vision.plugin.events;

import io.github.lunasaw.voglander.common.constant.task.TaskConstant;
import io.github.lunasaw.voglander.manager.domaon.dto.UserDTO;
import io.github.lunasaw.voglander.manager.manager.vision.VisionPluginEventManager;
import io.github.lunasaw.voglander.service.vision.plugin.events.VisionPluginRuntimeTask;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;

import javax.sql.DataSource;
import java.sql.SQLException;
import java.time.Clock;
import java.util.Optional;

/** Single-site authenticated operator access, independent of upload approval or the built-in admin ID. */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(prefix = "voglander.vision.plugins", name = "native-runtime-binding-enabled", havingValue = "true")
@Import(VisionPluginEventManager.class)
public class NativeVisionPluginTaskReadAccess {
    @Bean
    VisionPlanExecutionScope visionPlanExecutionScope(
        @Value("${voglander.vision-plugins.site-key:single-site}") String site,
        ObjectProvider<VisionPlanExecutionScope.CurrentAssignments> assignments,
        @Qualifier("nativeVisionPluginTaskEvents") VisionPluginTaskEventAccess access) {
        return new VisionPlanExecutionScope(site, assignments.getIfUnique(), access);
    }

    public VisionPluginRuntimeTask nativeVisionPluginRuntime(DataSource source, String site,
        ObjectProvider<VisionPluginRuntimeTask.PublishedCpuProfileLookup> catalog) {
        return runtime(new VisionPluginEventManager(source), site, catalog);
    }

    @Bean("nativeVisionPluginRuntime")
    VisionPluginRuntimeTask runtime(VisionPluginEventManager events,
        @Value("${voglander.vision-plugins.site-key:single-site}") String site,
        ObjectProvider<VisionPluginRuntimeTask.PublishedCpuProfileLookup> catalog) {
        var published = catalog.getIfUnique();
        return new VisionPluginRuntimeTask(Clock.systemDefaultZone(), site,
            published == null ? (s, p, v, r, d) -> Optional.empty() : published, events);
    }

    @Bean
    public VisionPluginTaskEventAccess nativeVisionPluginTaskEvents(VisionPluginRuntimeTask runtime,
        @Value("${voglander.vision-plugins.site-key:single-site}") String site) {
        return (UserDTO actor, String task) -> {
            if (actor == null || actor.getId() == null || !Integer.valueOf(1).equals(actor.getStatus())
                || actor.getPermissions() == null || !actor.getPermissions().contains(TaskConstant.PERMISSION_QUERY)) return Optional.empty();
            try {
                return runtime.mayRead(actor.getId(), task) ? Optional.of(new VisionPluginTaskEventAccess.AuthorizedTask(site,task)) : Optional.empty();
            } catch (SQLException unavailable) { return Optional.empty(); }
        };
    }
}
