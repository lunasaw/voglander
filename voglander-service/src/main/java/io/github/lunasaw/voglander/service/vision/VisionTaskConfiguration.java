package io.github.lunasaw.voglander.service.vision;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;

import io.github.lunasaw.voglander.manager.manager.BizTaskManager;
import io.github.lunasaw.voglander.manager.manager.DeviceChannelManager;
import io.github.lunasaw.voglander.manager.manager.DeviceManager;
import io.github.lunasaw.voglander.manager.manager.DevicePositionQueryManager;
import io.github.lunasaw.voglander.repository.vision.VisionEventStore;

@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(prefix = "voglander.vision", name = {"enabled", "fixture-tasks-enabled"}, havingValue = "true")
class VisionTaskConfiguration {
    @Bean
    LoopbackVisionTaskInput fixtureInput(DeviceManager devices, DeviceChannelManager channels, DevicePositionQueryManager positions,
        @Value("${voglander.vision.internal-token}") String token,
        @Value("${voglander.vision.fixture-bindings:}") String bindings,
        @Value("${voglander.device-map.coordinate-system:UNKNOWN}") String coordinateSystem,
        org.springframework.beans.factory.ObjectProvider<OnvifPersonSource> onvif) {
        return new LoopbackVisionTaskInput(token, devices, channels, positions, FixtureBindings.parse(bindings), coordinateSystem, onvif.getIfAvailable());
    }

    @Bean
    VisionTaskHandler fixtureTaskHandler(LoopbackVisionTaskInput input, VisionEventStore store, BizTaskManager tasks) {
        var completion = new VisionTaskCompletion(store);
        return new VisionTaskHandler(input, (context, data) -> {
            var task = tasks.getForExecution(context.taskId());
            if (task == null || !"RUNNING".equals(task.getState())) {
                throw new IllegalStateException("Vision task is not running; refusing to admit observations");
            }
            completion.complete(context, data);
        });
    }
}
