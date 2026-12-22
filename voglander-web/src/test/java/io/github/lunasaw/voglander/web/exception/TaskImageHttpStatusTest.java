package io.github.lunasaw.voglander.web.exception;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import io.github.lunasaw.voglander.client.service.image.ImageStorageService;
import io.github.lunasaw.voglander.common.constant.image.ImageConstant;
import io.github.lunasaw.voglander.common.exception.ServiceException;
import io.github.lunasaw.voglander.manager.domaon.dto.UserDTO;
import io.github.lunasaw.voglander.manager.domaon.dto.image.ImageAssetDTO;
import io.github.lunasaw.voglander.manager.manager.BizTaskManager;
import io.github.lunasaw.voglander.manager.manager.ImageAssetManager;
import io.github.lunasaw.voglander.manager.service.AuthService;
import io.github.lunasaw.voglander.service.image.ImageCollectionApplicationService;
import io.github.lunasaw.voglander.service.task.BizTaskCreateService;
import io.github.lunasaw.voglander.service.task.BusinessTaskAuthorizationService;
import io.github.lunasaw.voglander.web.api.auth.AuthenticatedUserResolver;
import io.github.lunasaw.voglander.web.api.image.ImageActorResolver;
import io.github.lunasaw.voglander.web.api.image.ImageAssetController;
import io.github.lunasaw.voglander.web.api.image.ImageCollectionController;
import io.github.lunasaw.voglander.web.api.image.ImageCollectionRegionController;
import io.github.lunasaw.voglander.web.api.image.ImageCollectionRegionRuleController;
import io.github.lunasaw.voglander.web.api.runtime.SharedApifox;
import io.github.lunasaw.voglander.web.api.task.BusinessTaskController;
import io.github.lunasaw.voglander.web.aspect.ControllerExceptionLogAspect;
import java.io.IOException;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.aop.aspectj.annotation.AspectJProxyFactory;
import org.springframework.http.MediaType;
import org.springframework.test.json.JsonCompareMode;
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

    private ImageActorResolver actor(String... permissions) {
        var user = new UserDTO();
        user.setId(7L);
        user.setPermissions(List.of(permissions));
        var auth = mock(AuthService.class);
        when(auth.getUserByToken("test")).thenReturn(user);
        return new ImageActorResolver(auth);
    }

    @Test
    void sharedImageContentReportsStorageReadFailure() throws Exception {
        String route = "/api/v1/images/{assetId}/content";
        var expected = SharedApifox.response("page:ImageAssets:failed", "GET", route);
        assertEquals(503, expected.status());
        var manager = mock(ImageAssetManager.class);
        var asset = new ImageAssetDTO();
        asset.setStatus("AVAILABLE");
        asset.setStorageKey("private/image");
        when(manager.getByAssetId("image")).thenReturn(asset);
        var storage = mock(ImageStorageService.class);
        when(storage.open("private/image")).thenThrow(new IOException("private provider failure"));
        var controller = new ImageAssetController(actor(ImageConstant.PERMISSION_ASSET_VIEW), manager,
            null, null, null, storage, null);
        mvc(controller).perform(get(route, "image").header("Authorization", "Bearer test"))
            .andExpect(status().is(expected.status())).andExpect(jsonPath("$.code").value(710007))
            .andExpect(content().json(expected.body(), JsonCompareMode.STRICT));
    }

    @Test
    void sharedRegionalCandidatesRequireCollectionPermission() throws Exception {
        String route = "/api/v1/image-collection-tasks/regions/{regionCode}/cameras";
        var expected = SharedApifox.response("page:ImageCollection:offline", "GET", route);
        assertEquals(403, expected.status());
        var controller = new ImageCollectionRegionController(actor(ImageConstant.PERMISSION_COLLECTION_QUERY), null);
        mvc(controller).perform(get(route, "440300").param("regionVersion", "1").header("Authorization", "Bearer test"))
            .andExpect(status().is(expected.status())).andExpect(jsonPath("$.code").value(710018))
            .andExpect(content().json(expected.body(), JsonCompareMode.STRICT));
    }

    @Test
    void sharedOneTimeCollectionRejectsSchedule() throws Exception {
        String route = "/api/v1/image-collection-tasks";
        var expected = SharedApifox.response("pair:image:invalidSchedule", "POST", route);
        assertEquals(400, expected.status());
        var service = new ImageCollectionApplicationService(mock(BizTaskCreateService.class), null, null, null, null, null);
        var controller = new ImageCollectionController(actor(ImageConstant.PERMISSION_COLLECTION_CREATE),
            service, null, null, null);
        mvc(controller).perform(post(route).header("Authorization", "Bearer test")
                .header("Idempotency-Key", "invalid-once").contentType(MediaType.APPLICATION_JSON).content("""
                    {"taskName":"once","collectionMode":"ONCE","deviceId":"d1","channelId":"c1",
                     "scheduleStartTime":1800000000000}
                    """))
            .andExpect(status().is(expected.status())).andExpect(jsonPath("$.code").value(710011))
            .andExpect(content().json(expected.body(), JsonCompareMode.STRICT));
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
