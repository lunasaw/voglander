package io.github.lunasaw.voglander.web.api.image;

import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import java.util.List;

import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import io.github.lunasaw.voglander.common.exception.ServiceException;
import io.github.lunasaw.voglander.manager.domaon.dto.UserDTO;
import io.github.lunasaw.voglander.manager.service.AuthService;
import io.github.lunasaw.voglander.service.image.ImageCollectionRegionService;
import io.github.lunasaw.voglander.service.image.ImageCollectionRegionService.Replacement;
import io.github.lunasaw.voglander.service.image.ImageCollectionRegionService.Settings;

class ImageCollectionRegionSettingsControllerTest {
    private static final String PATH = "/business-settings/image-collection-regions";

    @Test
    void onlyActiveSiteAdminMayReadOrReplaceAndConflictsHaveRealStatus() throws Exception {
        var auth = mock(AuthService.class);
        var service = mock(ImageCollectionRegionService.class);
        when(auth.getUserByToken("viewer")).thenReturn(actor(2L, 1));
        when(auth.getUserByToken("disabled")).thenReturn(actor(1L, 0));
        when(auth.getUserByToken("active")).thenReturn(actor(1L, 1));
        var mvc = MockMvcBuilders.standaloneSetup(new ImageCollectionRegionSettingsController(auth, service)).build();
        var body = "{\"regionVersion\":\"fixture-v1\",\"revision\":0,\"bindings\":[]}";
        mvc.perform(get(PATH)).andExpect(status().isForbidden());
        mvc.perform(get(PATH).header("Authorization", "Bearer viewer")).andExpect(status().isForbidden());
        mvc.perform(put(PATH).header("Authorization", "Bearer disabled").contentType(MediaType.APPLICATION_JSON).content(body))
            .andExpect(status().isForbidden());
        verifyNoInteractions(service);

        when(service.settings()).thenReturn(new Settings("fixture-v1", 0, "NONE", List.of()));
        mvc.perform(get(PATH).header("Authorization", "Bearer active")).andExpect(status().isOk())
            .andExpect(header().string("Cache-Control", "no-store")).andExpect(jsonPath("$.data.revision").value(0));
        when(service.replace(new Replacement("fixture-v1", 0L, List.of()))).thenThrow(new ServiceException(409, "stale"));
        mvc.perform(put(PATH).header("Authorization", "Bearer active").contentType(MediaType.APPLICATION_JSON).content(body))
            .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value(409));
    }

    private UserDTO actor(long id, int status) {
        var actor = new UserDTO();
        actor.setId(id);
        actor.setStatus(status);
        return actor;
    }
}
