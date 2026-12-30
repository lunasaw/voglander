package io.github.lunasaw.voglander.service.vision.runtime;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.context.runner.WebApplicationContextRunner;
import org.springframework.web.servlet.config.annotation.EnableWebMvc;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;

import io.github.lunasaw.voglander.manager.manager.vision.runtime.VisionTemplateDraftManager;
import io.github.lunasaw.voglander.manager.manager.vision.runtime.VisionTemplateManager;
import io.github.lunasaw.voglander.manager.manager.vision.runtime.VisionTemplateTaskManager;
import io.github.lunasaw.voglander.web.api.vision.pipeline.VisionTemplateController;
import io.github.lunasaw.voglander.web.api.vision.pipeline.VisionTemplateDraftController;
import io.github.lunasaw.voglander.web.api.vision.pipeline.VisionTemplateTaskController;

class VisionTemplateRuntimeSwitchTest {
    @TestConfiguration(proxyBeanMethods = false)
    @EnableWebMvc
    static class Routes { }

    @ParameterizedTest
    @ValueSource(strings = {"absent", "false"})
    void disabledRuntimeDoesNotExposeTemplateRoutesOrServices(String mode) {
        var runner = new WebApplicationContextRunner().withUserConfiguration(Routes.class,
            VisionTemplateController.class, VisionTemplateTaskController.class, VisionTemplateService.class,
            VisionTemplateTaskService.class, VisionTemplatePreviewService.class, VisionTemplateManager.class,
            VisionTemplateTaskManager.class, VisionTemplateDraftManager.class, VisionTemplateDraftController.class,
            VisionTemplateDraftService.class, VisionTemplateTrial.class, VisionTemplateInference.class);
        if ("false".equals(mode)) runner = runner.withPropertyValues("voglander.vision-runtime.enabled=false");
        runner.run(context -> {
            assertNull(context.getStartupFailure());
            assertTrue(context.getBeansOfType(VisionPipelineMenuAccess.class).isEmpty());
            assertTrue(context.getBeansOfType(VisionPipelineReviewAccess.class).isEmpty());
            assertTrue(context.getBeansOfType(VisionTemplateTaskService.class).isEmpty());
            assertTrue(context.getBeansOfType(VisionTemplatePreviewService.class).isEmpty());
            assertTrue(context.getBeansOfType(VisionTemplateManager.class).isEmpty());
            assertTrue(context.getBeansOfType(VisionTemplateDraftManager.class).isEmpty());
            assertTrue(context.getBeansOfType(VisionTemplateDraftService.class).isEmpty());
            assertTrue(context.getBeansOfType(VisionTemplateTrial.class).isEmpty());
            assertTrue(context.getBeansOfType(VisionTemplateInference.class).isEmpty());
            assertTrue(context.getBeansOfType(VisionTemplateTaskManager.class).isEmpty());
            assertTrue(context.getBean(RequestMappingHandlerMapping.class).getHandlerMethods().isEmpty());
        });
    }
}
