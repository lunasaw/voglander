package io.github.lunasaw.voglander.service.vision.python;

import io.github.lunasaw.voglander.client.vision.AssetReadClient;
import io.github.lunasaw.voglander.client.vision.PythonRuntimeSupervisor;
import io.github.lunasaw.voglander.client.vision.PythonWorkerTransport;
import java.nio.file.Path;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** Default wiring for a same-host UDS transport. Applications may provide either SPI bean. */
@Configuration
@ConditionalOnProperty(prefix = "voglander.vision-runtime", name = "enabled", havingValue = "true")
public class VisionPythonRuntimeConfiguration {
    @Bean
    @ConditionalOnMissingBean(PythonWorkerTransport.class)
    @ConditionalOnBean(AssetReadClient.class)
    @ConditionalOnProperty(prefix = "voglander.vision-runtime.python", name = "enabled", havingValue = "true")
    PythonWorkerTransport pythonWorkerTransport(AssetReadClient assets, VisionPythonRuntimeProperties properties) {
        return new UdsPythonWorkerTransport(assets, Path.of(properties.getSocket()), properties.getMaxImageBytes());
    }

    @Bean
    @ConditionalOnMissingBean(PythonRuntimeSupervisor.class)
    @ConditionalOnProperty(prefix = "voglander.vision-runtime.python", name = "enabled", havingValue = "true")
    PythonRuntimeSupervisor pythonRuntimeSupervisor(VisionPythonRuntimeProperties properties) {
        return new LocalPythonRuntimeSupervisor(properties);
    }
}
