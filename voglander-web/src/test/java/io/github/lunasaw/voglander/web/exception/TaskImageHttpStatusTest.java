package io.github.lunasaw.voglander.web.exception;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import io.github.lunasaw.voglander.common.exception.ServiceException;
import io.github.lunasaw.voglander.manager.manager.BizTaskManager;
import io.github.lunasaw.voglander.manager.manager.ImageAssetManager;
import io.github.lunasaw.voglander.service.task.BusinessTaskAuthorizationService;
import io.github.lunasaw.voglander.web.api.auth.AuthenticatedUserResolver;
import io.github.lunasaw.voglander.web.api.image.ImageActorResolver;
import io.github.lunasaw.voglander.web.api.image.ImageAssetController;
import io.github.lunasaw.voglander.web.api.image.ImageCollectionRegionRuleController;
import io.github.lunasaw.voglander.web.api.task.BusinessTaskController;
import io.github.lunasaw.voglander.web.aspect.ControllerExceptionLogAspect;
import org.junit.jupiter.api.Test;
import org.springframework.aop.aspectj.annotation.AspectJProxyFactory;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

class TaskImageHttpStatusTest {
    private MockMvc mvc(Object controller) {
        var factory = new AspectJProxyFactory(controller);
        factory.setProxyTargetClass(true);
        factory.addAspect(ControllerExceptionLogAspect.class);
        Object proxy = factory.getProxy();
        return MockMvcBuilders.standaloneSetup(proxy).setControllerAdvice(new GlobalExceptionHandler()).build();
    }

    @Test
    void missingTaskReachesGlobalStatusMapping() throws Exception {
        var controller = new BusinessTaskController(mock(BizTaskManager.class), null, null, null, null, null,
            mock(AuthenticatedUserResolver.class), mock(BusinessTaskAuthorizationService.class));
        mvc(controller).perform(get("/api/v1/business-tasks/missing").header("Authorization", "Bearer test"))
            .andExpect(status().isNotFound()).andExpect(jsonPath("$.code").value(720000));
    }

    @Test
    void missingImageReachesGlobalStatusMapping() throws Exception {
        var controller = new ImageAssetController(mock(ImageActorResolver.class), mock(ImageAssetManager.class),
            null, null, null, null, null, null, null);
        mvc(controller).perform(get("/api/v1/images/missing").header("Authorization", "Bearer test"))
            .andExpect(status().isNotFound()).andExpect(jsonPath("$.code").value(710004));
    }

    @Test
    void regionConflictReachesLocalHandlerForResponseEntity() throws Exception {
        var actor = mock(ImageActorResolver.class);
        when(actor.resolve("Bearer test")).thenThrow(new ServiceException(409, "规则冲突"));
        mvc(new ImageCollectionRegionRuleController(actor, null))
            .perform(post("/api/v1/image-collection-region-rules/rule/disable").header("Authorization", "Bearer test"))
            .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value(409));
    }
}
