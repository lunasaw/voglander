package io.github.lunasaw.voglander.web.api.image;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;
import java.util.function.Consumer;

import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import io.github.lunasaw.voglander.client.domain.image.ImageContent;
import io.github.lunasaw.voglander.client.service.image.ImageStorageService;
import io.github.lunasaw.voglander.common.constant.image.ImageConstant;
import io.github.lunasaw.voglander.intergration.wrapper.image.config.ImageProperties;
import io.github.lunasaw.voglander.manager.domaon.dto.UserDTO;
import io.github.lunasaw.voglander.manager.domaon.dto.image.ImageAssetDTO;
import io.github.lunasaw.voglander.manager.domaon.dto.image.ImageAssetEnrichedDTO;
import io.github.lunasaw.voglander.manager.manager.ImageAssetManager;
import io.github.lunasaw.voglander.manager.service.AuthService;
import io.github.lunasaw.voglander.service.image.ImageOrphanRecorder;
import io.github.lunasaw.voglander.service.image.ImageStorageReconciliationService;
import io.github.lunasaw.voglander.web.api.image.assembler.ImageAssetWebAssembler;
import io.github.lunasaw.voglander.web.exception.GlobalExceptionHandler;
import io.github.lunasaw.voglander.web.interceptor.JwtAuthInterceptor;

/** GET inputs and assertions from Apifox 9185444, vgl460-1..7, SHA-256
 * 727df45a5200a918b6169b91024efeb586f9827647384e3e8614732cf1c716b3. */
class ImageReconciliationReadTest {
    private static final String DETAIL = "/api/v1/images/{assetId}";
    private static final String CONTENT = DETAIL + "/content";
    private static final String ID = "img_aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa";
    private static final String LOGIN = "Bearer mock-reader";

    @Test
    void defaultReportPreservesSecondPageContent() throws Exception { verifyRead(true); }

    @Test
    void explicitCleanupPreservesSecondPageContent() throws Exception { verifyRead(false); }

    private static void verifyRead(boolean reportOnly) throws Exception {
        var auth = mock(AuthService.class);
        var actor = new UserDTO();
        actor.setId(7L);
        actor.setPermissions(List.of(ImageConstant.PERMISSION_ASSET_QUERY, ImageConstant.PERMISSION_ASSET_VIEW));
        when(auth.getUserByToken("mock-reader")).thenReturn(actor);
        var assets = mock(ImageAssetManager.class);
        var storage = mock(ImageStorageService.class);
        var properties = new ImageProperties();
        if (!reportOnly) properties.getStorage().setReconciliationReportOnly(false);
        var controller = new ImageAssetController(new ImageActorResolver(auth), assets, new ImageAssetWebAssembler(),
            null, null, storage, properties);
        MockMvc mvc = MockMvcBuilders.standaloneSetup(controller).addInterceptors(new JwtAuthInterceptor(auth))
            .setControllerAdvice(new GlobalExceptionHandler()).build();

        Set<String> objects = new HashSet<>(Set.of("images/new.jpg", "images/old.jpg"));
        List<ImageAssetDTO> rows = new ArrayList<>();
        for (long i = 1; i <= 1002; i++) {
            var row = new ImageAssetDTO();
            row.setId(i);
            row.setAssetId(i == 1001 ? ID : "img_" + i);
            row.setStorageKey("images/2026/10/01/" + row.getAssetId() + ".jpg");
            row.setStatus("AVAILABLE");
            row.setStorageProvider("LOCAL");
            if (i != 1000) objects.add(row.getStorageKey());
            rows.add(row);
        }
        var original = Set.copyOf(objects);
        var asset = rows.get(1000);
        var detail = new ImageAssetEnrichedDTO();
        detail.setAsset(asset);
        byte[] bytes = new byte[584];
        new java.util.Random(460).nextBytes(bytes);
        asset.setChecksum(HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)));
        asset.setContentType("image/jpeg");
        when(assets.getByAssetId(ID)).thenReturn(asset);
        when(assets.getEnrichedDetail(ID)).thenReturn(detail);
        doAnswer(call -> {
            rows.forEach(call.<Consumer<ImageAssetDTO>>getArgument(0));
            return null;
        }).when(assets).visitStorageInventory(any());
        when(storage.listFinalKeys()).thenAnswer(call -> Set.copyOf(objects));
        when(storage.missingForReconciliation(anyString())).thenAnswer(call -> !objects.contains(call.getArgument(0)));
        when(storage.delete(anyString())).thenAnswer(call -> objects.remove(call.getArgument(0)));
        when(storage.open(asset.getStorageKey())).thenAnswer(call -> {
            if (!objects.contains(asset.getStorageKey())) throw new IOException("missing object");
            return new ImageContent(new ByteArrayInputStream(bytes), bytes.length);
        });

        for (String path : List.of(DETAIL, CONTENT)) {
            mvc.perform(get(path, ID)).andExpect(status().isUnauthorized()).andExpect(jsonPath("$.code").value(401));
        }
        verifyNoInteractions(assets, storage);
        var service = new ImageStorageReconciliationService(storage, assets, properties, null, new ImageOrphanRecorder(),
            Clock.fixed(Instant.parse("2026-10-01T12:00:00Z"), ZoneOffset.UTC));
        String tag = null;
        for (int phase = 0; phase < 2; phase++) {
            mvc.perform(get(DETAIL, ID).header("Authorization", LOGIN)).andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0)).andExpect(jsonPath("$.data.assetId").value(ID))
                .andExpect(jsonPath("$.data.status").value("AVAILABLE"));
            var stream = mvc.perform(get(CONTENT, ID).header("Authorization", LOGIN))
                .andExpect(status().isOk()).andExpect(request().asyncStarted()).andReturn();
            var response = mvc.perform(asyncDispatch(stream)).andExpect(status().isOk())
                .andExpect(header().string("X-Content-Type-Options", "nosniff"))
                .andExpect(content().bytes(bytes)).andReturn().getResponse();
            assertEquals("\"sha256:" + asset.getChecksum() + "\"", response.getHeader("ETag"));
            if (phase == 0) {
                tag = response.getHeader("ETag");
                service.reconcile();
                service.reconcile();
            } else {
                assertEquals(tag, response.getHeader("ETag"));
                assertTrue(response.getHeader("Cache-Control").contains("private"));
            }
        }
        mvc.perform(get(CONTENT, ID).header("Authorization", LOGIN).header("If-None-Match", tag))
            .andExpect(status().isNotModified()).andExpect(header().string("ETag", tag))
            .andExpect(content().bytes(new byte[0]));
        verify(storage, times(2)).open(asset.getStorageKey());
        assertEquals(2, service.lastReport().unregisteredObjects());
        assertEquals(1, service.lastReport().missingAssets());
        assertEquals(original, objects);
    }
}
