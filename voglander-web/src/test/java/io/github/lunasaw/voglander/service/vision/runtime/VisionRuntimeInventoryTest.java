package io.github.lunasaw.voglander.service.vision.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

import java.util.Arrays;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import io.github.lunasaw.voglander.client.service.image.ImageStorageService;
import io.github.lunasaw.voglander.client.service.image.MediaSnapshotAdapter;
import io.github.lunasaw.voglander.client.vision.AssetReadClient;
import io.github.lunasaw.voglander.client.vision.PythonPluginExecutor;
import io.github.lunasaw.voglander.client.vision.VisionNodeExecutor;
import io.github.lunasaw.voglander.intergration.wrapper.image.config.ImageProperties;
import io.github.lunasaw.voglander.manager.manager.ImageAssetManager;
import io.github.lunasaw.voglander.service.image.CaptureStreamLeaseService;
import io.github.lunasaw.voglander.service.image.ImageValidationService;
import io.github.lunasaw.voglander.service.vision.orchestration.NodeKind;
import io.github.lunasaw.voglander.service.vision.python.VisionPythonPersonNodeExecutor;
import io.github.lunasaw.voglander.service.vision.python.VisionPythonRuntimeProperties;
import io.github.lunasaw.voglander.service.vision.runtime.node.VisionBrightnessNodeExecutor;
import io.github.lunasaw.voglander.service.vision.runtime.node.VisionContrastNodeExecutor;
import io.github.lunasaw.voglander.service.vision.runtime.node.VisionMetricThresholdNodeExecutor;
import io.github.lunasaw.voglander.service.vision.runtime.node.VisionMetricReporterNodeExecutor;
import io.github.lunasaw.voglander.service.vision.runtime.node.VisionEventReporterNodeExecutor;
import io.github.lunasaw.voglander.service.vision.runtime.node.VisionImageAssetStoreNodeExecutor;
import io.github.lunasaw.voglander.service.vision.runtime.node.VisionPersonConfidenceNodeExecutor;
import io.github.lunasaw.voglander.service.vision.runtime.node.VisionZlmSnapshotNodeExecutor;

/** Exercise the real executor conditions without booting the application or any external dependency. */
class VisionRuntimeInventoryTest {
    private static final Map<String, Class<? extends VisionNodeExecutor>> EXECUTORS = Map.of(
        "zlm.getSnap", VisionZlmSnapshotNodeExecutor.class,
        "image.asset.store", VisionImageAssetStoreNodeExecutor.class,
        "image.brightness", VisionBrightnessNodeExecutor.class,
        "image.contrast", VisionContrastNodeExecutor.class,
        "metric.threshold", VisionMetricThresholdNodeExecutor.class,
        "metric.reporter", VisionMetricReporterNodeExecutor.class,
        "yolo.person", VisionPythonPersonNodeExecutor.class,
        "event.reporter", VisionEventReporterNodeExecutor.class,
        "person.confidence", VisionPersonConfidenceNodeExecutor.class);

    static void assertExecutors(Collection<VisionNodeExecutor> nodes) {
        // toMap also rejects duplicate registrations of a kind.
        assertEquals(EXECUTORS, nodes.stream().collect(Collectors.toMap(VisionNodeExecutor::kind, Object::getClass)));
    }

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
        .withUserConfiguration(EXECUTORS.values().toArray(Class<?>[]::new))
        .withPropertyValues("voglander.vision-runtime.python.enabled=true");

    @Test
    void disabledRuntimeDoesNotRegisterExecutors() {
        runner.withPropertyValues("voglander.vision-runtime.enabled=false")
            .run(context -> assertTrue(context.getBeansOfType(VisionNodeExecutor.class).isEmpty()));
    }

    @Test
    void enabledRuntimeBindsExactlyTheTrustedKinds() {
        assertEquals(EXECUTORS.keySet().stream().sorted().toList(),
            Arrays.stream(NodeKind.values()).map(NodeKind::wireName).sorted().toList());
        runner.withPropertyValues("voglander.vision-runtime.enabled=true")
            .withInitializer(context -> {
                // Use prepared singletons so Spring never autowires persistence into mocked managers.
                for (var type : List.of(CaptureStreamLeaseService.class, MediaSnapshotAdapter.class,
                    ImageProperties.class, ImageStorageService.class, ImageAssetManager.class,
                    ImageValidationService.class, AssetReadClient.class, PythonPluginExecutor.class, VisionPythonRuntimeProperties.class)) {
                    context.getBeanFactory().registerSingleton(type.getName(), mock(type));
                }
            })
            .run(context -> assertExecutors(context.getBeansOfType(VisionNodeExecutor.class).values()));
    }

    @Test
    void builtinInventoryDoesNotRequireAnyPythonBeans() {
        runner.withPropertyValues("voglander.vision-runtime.enabled=true", "voglander.vision-runtime.python.enabled=false")
            .withInitializer(context -> {
                for (var type : List.of(CaptureStreamLeaseService.class, MediaSnapshotAdapter.class,
                    ImageProperties.class, ImageStorageService.class, ImageAssetManager.class,
                    ImageValidationService.class, AssetReadClient.class)) {
                    context.getBeanFactory().registerSingleton(type.getName(), mock(type));
                }
            }).run(context -> {
                var expected = new java.util.HashMap<>(EXECUTORS);
                expected.remove("yolo.person");
                assertEquals(expected, context.getBeansOfType(VisionNodeExecutor.class).values().stream()
                    .collect(Collectors.toMap(VisionNodeExecutor::kind, Object::getClass)));
            });
    }
}
