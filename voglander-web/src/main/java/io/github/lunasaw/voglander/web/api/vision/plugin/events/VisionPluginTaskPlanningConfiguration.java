package io.github.lunasaw.voglander.web.api.vision.plugin.events;

import io.github.lunasaw.voglander.manager.manager.vision.VisionPluginEventManager;
import io.github.lunasaw.voglander.service.tianyan.TianyanRegionCatalog;
import io.github.lunasaw.voglander.service.vision.plugin.events.VisionPluginTaskPlanning;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;

import javax.sql.DataSource;
import java.time.Clock;
import java.util.Optional;

@Configuration(proxyBeanMethods=false)
@ConditionalOnProperty(prefix="voglander.vision.plugins",name="task-planning-enabled",havingValue="true")
@Import(VisionPluginEventManager.class)
public class VisionPluginTaskPlanningConfiguration {
    public VisionPluginTaskPlanning visionPluginTaskPlanning(DataSource source, String site,
        ObjectProvider<VisionPluginTaskPlanning.TrustedProjection> projection, ObjectProvider<TianyanRegionCatalog> regions) {
        return planning(new VisionPluginEventManager(source), site, projection, regions);
    }

    @Bean("visionPluginTaskPlanning")
    VisionPluginTaskPlanning planning(VisionPluginEventManager events,
        @Value("${voglander.vision-plugins.site-key:single-site}") String site,
        ObjectProvider<VisionPluginTaskPlanning.TrustedProjection> projection,
        ObjectProvider<TianyanRegionCatalog> regions) {
        var catalog=regions.getIfUnique();
        return new VisionPluginTaskPlanning(Clock.systemDefaultZone(),site,projection.getIfUnique(),(code,version)->{
            if(catalog==null || !catalog.version().equals(version)) return Optional.empty();
            return Optional.ofNullable(catalog.administrativeRegion(code)).map(TianyanRegionCatalog.AdministrativeRegion::label);
        }, events);
    }
}
