package io.github.lunasaw.voglander.web.api.vision.plugin;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import io.github.lunasaw.voglander.client.vision.VisionNodeExecutor;
import io.github.lunasaw.voglander.manager.assembler.BizTaskAssembler;
import io.github.lunasaw.voglander.manager.assembler.BizTaskExecutionAssembler;
import io.github.lunasaw.voglander.manager.manager.BizTaskManager;
import io.github.lunasaw.voglander.manager.manager.RuntimeSettingsManager;
import io.github.lunasaw.voglander.manager.manager.vision.runtime.VisionPluginFlowManager;
import io.github.lunasaw.voglander.manager.service.AuthService;
import io.github.lunasaw.voglander.manager.service.BizTaskExecutionService;
import io.github.lunasaw.voglander.manager.service.BizTaskService;
import io.github.lunasaw.voglander.repository.mapper.BizTaskMapper;
import io.github.lunasaw.voglander.repository.mapper.vision.VisionOrchestrationMapper;
import io.github.lunasaw.voglander.repository.mapper.vision.VisionOrchestrationRevisionMapper;
import io.github.lunasaw.voglander.repository.mapper.vision.VisionPipelineStateMapper;
import io.github.lunasaw.voglander.repository.mapper.vision.VisionPipelineTaskMapper;
import io.github.lunasaw.voglander.repository.mapper.vision.VisionPluginFlowMapper;
import io.github.lunasaw.voglander.repository.mapper.vision.VisionTemplateMapper;
import io.github.lunasaw.voglander.service.vision.flow.PluginFlowAccess;
import io.github.lunasaw.voglander.service.vision.flow.PluginFlowInstances;
import io.github.lunasaw.voglander.service.vision.flow.PluginFlowTasks;
import io.github.lunasaw.voglander.service.vision.python.VisionPythonPluginExecutor;
import io.github.lunasaw.voglander.service.vision.runtime.VisionPipelineTaskHandler;
import io.github.lunasaw.voglander.service.vision.runtime.VisionPipelineTaskService;
import io.github.lunasaw.voglander.service.vision.runtime.VisionPluginOperations;
import io.github.lunasaw.voglander.service.vision.runtime.node.VisionBrightnessNodeExecutor;
import io.github.lunasaw.voglander.service.vision.runtime.node.VisionContrastNodeExecutor;
import io.github.lunasaw.voglander.service.vision.runtime.node.VisionImageAssetStoreNodeExecutor;
import io.github.lunasaw.voglander.service.vision.runtime.node.VisionMetricReporterNodeExecutor;
import io.github.lunasaw.voglander.service.vision.runtime.node.VisionMetricThresholdNodeExecutor;
import io.github.lunasaw.voglander.service.vision.runtime.node.VisionZlmSnapshotNodeExecutor;
import io.github.lunasaw.voglander.web.api.auth.AuthenticatedUserResolver;
import io.github.lunasaw.voglander.web.api.business.runtime.PythonPluginManagementSettings;
import io.github.lunasaw.voglander.web.api.vision.pipeline.PluginFlowController;
import io.github.lunasaw.voglander.web.aspect.ControllerExceptionLogAspect;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.autoconfigure.aop.AopAutoConfiguration;
import org.springframework.boot.autoconfigure.transaction.TransactionAutoConfiguration;
import org.springframework.boot.autoconfigure.validation.ValidationAutoConfiguration;
import org.springframework.boot.autoconfigure.web.servlet.WebMvcAutoConfiguration;
import org.springframework.boot.test.context.runner.WebApplicationContextRunner;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;

/** No database, scheduler, worker or HTTP server. Exercise the real controller dependency graph. */
class PluginFlowContextTest {
    @ParameterizedTest
    @ValueSource(strings = {"absent", "false"})
    void flowBeansLoadWithTaskRuntimeEnabledWithoutVisionRuntime(String mode) {
        var mapper = mock(VisionPluginFlowMapper.class);
        when(mapper.administrator()).thenReturn(1);
        var runner = new WebApplicationContextRunner()
            .withPropertyValues("voglander.task.enabled=true", "voglander.task.runtime-enabled=true")
            .withConfiguration(AutoConfigurations.of(AopAutoConfiguration.class, TransactionAutoConfiguration.class,
                ValidationAutoConfiguration.class, WebMvcAutoConfiguration.class))
            .withUserConfiguration(PluginFlowController.class, AuthenticatedUserResolver.class,
                BizTaskManager.class, BizTaskAssembler.class, BizTaskExecutionAssembler.class,
                ControllerExceptionLogAspect.class, PluginFlowAccess.class, PluginFlowTasks.class,
                PluginFlowInstances.class, VisionPluginOperations.class, VisionPluginFlowManager.class,
                PluginFlowSettings.class, PythonPluginManagementSettings.class, VisionPipelineTaskService.class,
                VisionPipelineTaskHandler.class, VisionPythonPluginExecutor.class, VisionZlmSnapshotNodeExecutor.class,
                VisionImageAssetStoreNodeExecutor.class, VisionBrightnessNodeExecutor.class, VisionContrastNodeExecutor.class,
                VisionMetricThresholdNodeExecutor.class, VisionMetricReporterNodeExecutor.class)
            .withBean(PlatformTransactionManager.class, () -> mock(PlatformTransactionManager.class))
            .withBean(AuthService.class, () -> mock(AuthService.class))
            .withBean(BizTaskService.class, () -> mock(BizTaskService.class))
            .withBean(BizTaskExecutionService.class, () -> mock(BizTaskExecutionService.class))
            .withBean(BizTaskMapper.class, () -> mock(BizTaskMapper.class))
            .withBean(RuntimeSettingsManager.class, () -> mock(RuntimeSettingsManager.class))
            .withBean(VisionPluginFlowMapper.class, () -> mapper)
            .withBean(VisionOrchestrationMapper.class, () -> mock(VisionOrchestrationMapper.class))
            .withBean(VisionOrchestrationRevisionMapper.class, () -> mock(VisionOrchestrationRevisionMapper.class))
            .withBean(VisionPipelineStateMapper.class, () -> mock(VisionPipelineStateMapper.class))
            .withBean(VisionPipelineTaskMapper.class, () -> mock(VisionPipelineTaskMapper.class))
            .withBean(VisionTemplateMapper.class, () -> mock(VisionTemplateMapper.class));
        if ("false".equals(mode)) runner = runner.withPropertyValues("voglander.vision-runtime.enabled=false");
        runner.run(context -> {
            assertThat(context).hasNotFailed().hasSingleBean(PluginFlowController.class)
                .doesNotHaveBean(VisionPipelineTaskService.class).doesNotHaveBean(VisionPipelineTaskHandler.class)
                .doesNotHaveBean(VisionNodeExecutor.class).doesNotHaveBean(VisionPythonPluginExecutor.class);
            var handlers = context.getBean(RequestMappingHandlerMapping.class).getHandlerMethods();
            assertThat(handlers.values()).filteredOn(m -> m.getBeanType() == PluginFlowController.class).hasSize(8);
            var catalog = context.getBean(PluginFlowAccess.class).catalog(1);
            assertThat(catalog.reason()).isNotBlank();
            assertThat(catalog.channels()).isEmpty();
            assertThat(catalog.plugins()).isNotEmpty().allMatch(p -> p.reason() != null);
        });
    }
}
