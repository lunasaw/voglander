package io.github.lunasaw.voglander.web.api.runtime;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;

import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.fasterxml.jackson.databind.JsonNode;
import io.github.lunasaw.voglander.client.domain.image.ImageContent;
import io.github.lunasaw.voglander.client.domain.image.ImagePromoteCommand;
import io.github.lunasaw.voglander.client.domain.image.ImageStageCommand;
import io.github.lunasaw.voglander.client.domain.image.StagedImage;
import io.github.lunasaw.voglander.client.domain.image.StoredImage;
import io.github.lunasaw.voglander.client.service.image.ImageStorageService;
import io.github.lunasaw.voglander.intergration.wrapper.image.config.ImageProperties;
import io.github.lunasaw.voglander.manager.domaon.dto.image.ImageAssetCreateResultDTO;
import io.github.lunasaw.voglander.manager.domaon.dto.image.ImageAssetDTO;
import io.github.lunasaw.voglander.manager.domaon.dto.image.ImageAssetEnrichedDTO;
import io.github.lunasaw.voglander.manager.domaon.dto.image.ImageAssetQueryDTO;
import io.github.lunasaw.voglander.manager.domaon.dto.image.ImageAssetSourceDTO;
import io.github.lunasaw.voglander.manager.domaon.dto.image.ImageAssetStatisticsDTO;
import io.github.lunasaw.voglander.manager.manager.ImageAssetManager;
import io.github.lunasaw.voglander.service.image.ImageAssetLifecycleService;
import io.github.lunasaw.voglander.service.image.ImageAssetReadService;
import io.github.lunasaw.voglander.service.image.ImageIngestCommand;
import io.github.lunasaw.voglander.service.image.ImageIngestService;
import io.github.lunasaw.voglander.service.image.ImageThumbnailService;
import io.github.lunasaw.voglander.service.image.ImageThumbnailTransformer;
import io.github.lunasaw.voglander.service.image.ImageValidationService;
import io.github.lunasaw.voglander.web.api.image.ImageActorResolver;
import io.github.lunasaw.voglander.web.api.image.ImageAssetController;
import io.github.lunasaw.voglander.web.api.image.assembler.ImageAssetWebAssembler;
import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.support.TransactionOperations;

class ImageAssetWorkflowContractTest extends WorkflowReplay {
    private final ImageAssetManager manager = mock(ImageAssetManager.class);
    private final ImageStorageService storage = mock(ImageStorageService.class);
    private final Map<String, byte[]> files = new HashMap<>();
    private final Map<String, ImageAssetEnrichedDTO> rows = new HashMap<>();
    private final AtomicBoolean failDelete = new AtomicBoolean();
    private final ImageIngestService ingest;
    private final ImageThumbnailService thumbnails;
    private final Object controller;
    private final byte[] jpeg;

    ImageAssetWorkflowContractTest() throws Exception {
        super("assets-287.json", "3704c41174aac8047fb89a518875101fd929a6ff4b0d07aaf31daa80a206ed7c");
        var image = Path.of("scripts/backend-regression/runner/kits/business/vgl-synthetic.jpg");
        jpeg = Files.readAllBytes(Files.exists(image) ? image : Path.of("..").resolve(image));
        assertEquals(cases.at("/9148011/1/include/checksum").asText(), digest(jpeg));
        admin.setPermissions(List.of("Image:Asset:Query", "Image:Asset:Upload", "Image:Asset:View", "Image:Asset:Download",
            "Image:Asset:Delete"));
        configureFiles();
        configureRows();
        var properties = new ImageProperties();
        ingest = new ImageIngestService(storage, new ImageValidationService(), manager, properties);
        var lifecycle = new ImageAssetLifecycleService(manager, storage, TransactionOperations.withoutTransaction());
        var read = new ImageAssetReadService(manager, storage);
        thumbnails = new ImageThumbnailService(read, new ImageThumbnailTransformer(), properties);
        controller = advised(new ImageAssetController(new ImageActorResolver(auth), manager, new ImageAssetWebAssembler(),
            ingest, lifecycle, storage, properties, read, thumbnails));
    }

    @AfterEach
    void releaseWorkers() {
        thumbnails.close();
    }

    private static String digest(byte[] bytes) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    }

    private void configureFiles() throws Exception {
        when(storage.stage(any(), any())).thenAnswer(i -> {
            var key = "stage/" + i.getArgument(0, ImageStageCommand.class).assetId();
            var bytes = i.getArgument(1, InputStream.class).readAllBytes();
            files.put(key, bytes);
            return new StagedImage(key, bytes.length, digest(bytes));
        });
        when(storage.openStaged(anyString())).thenAnswer(i -> new ByteArrayInputStream(files.get(i.getArgument(0, String.class))));
        doAnswer(i -> files.remove(i.getArgument(0, String.class))).when(storage).discardStaged(anyString());
        when(storage.promote(any())).thenAnswer(i -> {
            var request = i.getArgument(0, ImagePromoteCommand.class);
            var bytes = files.remove(request.stagingKey());
            files.put(request.finalKey(), bytes);
            return new StoredImage(request.finalKey(), bytes.length);
        });
        when(storage.open(anyString())).thenAnswer(i -> {
            byte[] bytes = files.get(i.getArgument(0, String.class));
            return new ImageContent(new ByteArrayInputStream(bytes), bytes.length);
        });
        when(storage.exists(anyString())).thenAnswer(i -> files.containsKey(i.getArgument(0, String.class)));
        when(storage.delete(anyString())).thenAnswer(i ->
            !failDelete.getAndSet(false) && files.remove(i.getArgument(0, String.class)) != null);
    }

    private void configureRows() {
        when(manager.createWithSource(any(), any())).thenAnswer(i -> {
            ImageAssetDTO asset = i.getArgument(0);
            ImageAssetSourceDTO source = i.getArgument(1);
            asset.setStatus("AVAILABLE");
            asset.setVersion(0);
            var row = new ImageAssetEnrichedDTO();
            row.setAsset(asset);
            row.setSource(source);
            assertNull(rows.put(asset.getAssetId(), row));
            return new ImageAssetCreateResultDTO(true, asset, source);
        });
        when(manager.findByIdempotency(any(), any(), anyString())).thenAnswer(i ->
            rows.values().stream().map(ImageAssetEnrichedDTO::getAsset)
                .filter(a -> a.getOwnerType().equals(i.getArgument(0)) && a.getOwnerId().equals(i.getArgument(1))
                    && i.getArgument(2, String.class).equals(a.getIdempotencyKey())).findFirst().orElse(null));
        when(manager.getByAssetId(anyString())).thenAnswer(i -> asset(i.getArgument(0)));
        when(manager.getByAssetId(anyString(), isNull(), isNull())).thenAnswer(i -> asset(i.getArgument(0)));
        when(manager.getSourceByAssetId(anyString())).thenAnswer(i -> rows.get(i.getArgument(0, String.class)).getSource());
        when(manager.getEnrichedDetail(anyString())).thenAnswer(i -> rows.get(i.getArgument(0, String.class)));
        when(manager.statistics(isNull(), isNull())).thenReturn(new ImageAssetStatisticsDTO());
        when(manager.getEnrichedPage(any(), anyLong(), anyLong())).thenAnswer(i -> {
            ImageAssetQueryDTO query = i.getArgument(0);
            var result = rows.values().stream()
                .filter(r -> query.getAssetName() == null || query.getAssetName().equals(r.getAsset().getAssetName()))
                .filter(r -> query.getStatus() == null ? !"DELETED".equals(r.getAsset().getStatus())
                    : query.getStatus().equals(r.getAsset().getStatus())).toList();
            var page = new Page<ImageAssetEnrichedDTO>(1, 20, result.size());
            page.setRecords(result);
            return page;
        });
        when(manager.markDeleting(anyString(), anyInt(), any())).thenAnswer(i -> update(i.getArgument(0), i.getArgument(1), "DELETING"));
        when(manager.markDeleted(anyString(), anyInt(), any())).thenAnswer(i -> update(i.getArgument(0), i.getArgument(1), "DELETED"));
        when(manager.markDeleteFailed(anyString(), anyInt(), any(), any(), any()))
            .thenAnswer(i -> update(i.getArgument(0), i.getArgument(1), "DELETE_FAILED"));
    }

    private ImageAssetDTO asset(String id) {
        return rows.containsKey(id) ? rows.get(id).getAsset() : null;
    }

    private boolean update(String id, int version, String state) {
        var row = asset(id);
        if (row == null || row.getVersion() != version) return false;
        row.setStatus(state);
        row.setVersion(version + 1);
        return true;
    }

    @Override
    MockHttpServletRequestBuilder build(URI uri, HttpMethod method, JsonNode step) {
        if (!step.has("form")) return super.build(uri, method, step);
        JsonNode form = step.get("form");
        var file = new MockMultipartFile("file", form.get("file").asText(), form.path("contentType").asText("image/jpeg"),
            form.has("content") ? form.get("content").asText().getBytes(StandardCharsets.UTF_8) : jpeg);
        var builder = multipart(uri).file(file);
        if (form.has("assetName")) builder.param("assetName", form.get("assetName").asText());
        return builder;
    }

    @Override
    void before(int scenario, JsonNode step, MockHttpServletRequestBuilder request) {
        step.path("headers").fields().forEachRemaining(h -> request.header(h.getKey(), expand(h.getValue().asText())));
        if (scenario == 9148011 && step.get("step").asInt() == 12) failDelete.set(true);
    }

    @Override
    void check(int scenario, JsonNode step, JsonNode body) {
        var data = body.path("data");
        int n = step.get("step").intValue();
        if (step.has("include")) {
            step.get("include").fields().forEachRemaining(field -> assertEquals(field.getValue(), data.required(field.getKey())));
        }
        assertFalse(body.has("storageKey") || data.has("storageKey") || data.has("idempotencyKey"));
        if (step.get("code").asInt() != 0) return;
        if (scenario == 9147898) {
            assertTrue(data.isObject());
            if (n == 2) assertTrue(data.required("items").isArray());
        }
        if (scenario == 9148012 && n == 2) {
            assertEquals(1, data.required("total").intValue());
            assertEquals("DELETE_FAILED", data.at("/items/0/status").asText());
            vars.put("priorId", data.at("/items/0/assetId").asText());
        }
        if (data.has("assetId")) {
            String assetId = data.get("assetId").asText();
            assertTrue(assetId.matches("img_[a-f0-9]{32}"));
            if (scenario == 9148011 && n == 2) vars.put("imgId", assetId);
            assertEquals(vars.get(scenario == 9148011 ? "imgId" : "priorId"), assetId);
            assertEquals(asset(assetId).getStatus(), data.required("status").asText());
        }
        if (step.get("path").asText().endsWith("delete:retry") || step.get("route").asText().startsWith("DELETE "))
            assertTrue(data.booleanValue());
    }

    @Override
    void binary(String id, JsonNode step, MockHttpServletResponse response) throws Exception {
        String path = step.get("path").asText();
        boolean thumb = path.contains("/thumbnail");
        String tag = thumb ? (path.endsWith("table") ? "tableTag" : "galleryTag") : "contentTag";
        byte[] bytes = response.getContentAsByteArray();
        if (response.getStatus() == 304) {
            assertEquals(vars.get(tag), response.getHeader("ETag"));
            assertEquals(0, bytes.length);
            return;
        }
        assertTrue(response.getContentType().startsWith("image/jpeg"), id);
        assertEquals("nosniff", response.getHeader("X-Content-Type-Options"));
        assertTrue(response.getHeader("Content-Disposition").contains(path.endsWith("/download") ? "attachment" : "inline"));
        String etag = response.getHeader("ETag");
        if (thumb) {
            assertTrue(response.getHeader("Cache-Control").contains("private"));
            assertTrue(response.getHeaders("Vary").contains("Authorization"));
            assertNotEquals(vars.get("contentTag"), etag);
            assertTrue(etag.matches("\"sha256:[a-f0-9]{64}\""));
            assertNotNull(javax.imageio.ImageIO.read(new ByteArrayInputStream(bytes)));
        } else {
            assertArrayEquals(jpeg, bytes);
            assertEquals("\"sha256:" + digest(bytes) + "\"", etag);
        }
        vars.put(tag, etag);
    }

    @Test
    void emptyPagesMissingAssetsAndInvalidUpload() {
        run(List.of(controller), 9147898, 9147899, 9147907);
        assertTrue(files.isEmpty() && rows.isEmpty());
        assertEquals(19, calls.size());
    }

    @Test
    void uploadReplayStreamThumbnailsAndRecoverDelete() throws Exception {
        run(List.of(controller), 9148011);
        verify(storage, times(1)).promote(any());
        assertTrue(files.isEmpty());
        assertEquals(1, rows.size());
        assertEquals("DELETED", asset(vars.get("imgId")).getStatus());
        assertEquals(20, calls.size());
    }

    @Test
    void retryExistingFailureAndKeepCleanupIdempotent() throws Exception {
        var expected = cases.at("/9148012/2/include");
        var existing = ingest.ingestUpload(new ImageIngestCommand("USER", "1", null, null,
            expected.get("originalFilename").asText(), "image/jpeg", expected.get("assetName").asText()), new ByteArrayInputStream(jpeg));
        existing.setStatus("DELETE_FAILED");
        run(List.of(controller), 9148012);
        assertEquals("DELETED", existing.getStatus());
        verify(storage).delete(existing.getStorageKey());
        assertTrue(files.isEmpty());
        assertEquals(9, calls.size());
    }
}
