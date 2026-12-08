package io.github.lunasaw.voglander.web.api.image;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;

import io.github.lunasaw.voglander.common.constant.image.ImageConstant;
import io.github.lunasaw.voglander.common.exception.ServiceException;
import io.github.lunasaw.voglander.manager.domaon.dto.UserDTO;
import io.github.lunasaw.voglander.manager.service.AuthService;
import io.github.lunasaw.voglander.service.image.ImageCollectionRegionService;

class ImageCollectionRegionControllerTest {
    @Test
    void lookupRunsWithoutMapKeyForCollectionQueryActor() throws Exception {
        var auth = mock(AuthService.class);
        var user = new UserDTO();
        user.setId(9L);
        user.setPermissions(List.of(ImageConstant.PERMISSION_COLLECTION_QUERY));
        when(auth.getUserByToken("bearer")).thenReturn(user);
        var controller = new ImageCollectionRegionController(new ImageActorResolver(auth), mock(ImageCollectionRegionService.class));
        var catalog = new io.github.lunasaw.voglander.service.tianyan.TianyanRegionCatalog(false, "", "", "", true);
        var lookup = new io.github.lunasaw.voglander.service.tianyan.AdministrativeRegionLookup(catalog, "", "", false);
        org.springframework.test.util.ReflectionTestUtils.setField(controller, "regionLookup", lookup);
        var mvc = org.springframework.test.web.servlet.setup.MockMvcBuilders.standaloneSetup(controller).build();
        mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get("/api/v1/image-collection-tasks/regions/lookup")
            .header("Authorization", "Bearer bearer").param("q", "469001"))
            .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isOk())
            .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$.data.items[0].parentCode").value("460000"));
    }

    @Test
    void cameraListingRequiresCreateEvenWhenActorCanQueryHistory() {
        var auth = mock(AuthService.class);
        var service = mock(ImageCollectionRegionService.class);
        var user = new UserDTO();
        user.setId(9L);
        user.setPermissions(List.of(ImageConstant.PERMISSION_COLLECTION_QUERY));
        when(auth.getUserByToken("bearer")).thenReturn(user);
        var request = new MockHttpServletRequest();
        request.addHeader("Authorization", "Bearer bearer");
        var controller = new ImageCollectionRegionController(new ImageActorResolver(auth), service);
        assertThrows(ServiceException.class, () -> controller.candidates(request, "440000", "fixture-v1"));
        verifyNoInteractions(service);
        controller.directory(request, null, null);
        verify(service).directory(null, null);
    }
}
