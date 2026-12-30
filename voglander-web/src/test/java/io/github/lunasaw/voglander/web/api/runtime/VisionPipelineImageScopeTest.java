package io.github.lunasaw.voglander.web.api.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.springframework.test.util.ReflectionTestUtils.setField;

import java.time.LocalDateTime;
import java.util.List;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.transaction.support.TransactionOperations;

import com.baomidou.mybatisplus.annotation.DbType;
import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.extension.plugins.MybatisPlusInterceptor;
import com.baomidou.mybatisplus.extension.plugins.inner.PaginationInnerInterceptor;
import com.baomidou.mybatisplus.extension.spring.MybatisSqlSessionFactoryBean;

import io.github.lunasaw.voglander.client.service.image.ImageStorageService;
import io.github.lunasaw.voglander.intergration.wrapper.image.config.ImageProperties;
import io.github.lunasaw.voglander.manager.domaon.dto.image.ImageAssetDTO;
import io.github.lunasaw.voglander.manager.domaon.dto.image.ImageAssetQueryDTO;
import io.github.lunasaw.voglander.manager.domaon.dto.image.ImageAssetSourceDTO;
import io.github.lunasaw.voglander.manager.manager.BusinessTaskSseEventPublisher;
import io.github.lunasaw.voglander.manager.manager.ImageAssetManager;
import io.github.lunasaw.voglander.repository.mapper.ImageAssetMapper;
import io.github.lunasaw.voglander.repository.mapper.ImageAssetSourceMapper;
import io.github.lunasaw.voglander.service.image.ImageAssetLifecycleService;
import io.github.lunasaw.voglander.service.image.ImageAssetReadService;
import io.github.lunasaw.voglander.service.image.ImageIngestService;
import io.github.lunasaw.voglander.service.image.ImageThumbnailService;
import io.github.lunasaw.voglander.service.image.ImageThumbnailTransformer;
import io.github.lunasaw.voglander.web.api.image.ImageActorResolver;
import io.github.lunasaw.voglander.web.api.image.ImageAssetController;
import io.github.lunasaw.voglander.web.api.image.assembler.ImageAssetWebAssembler;

class VisionPipelineImageScopeTest {
    private static final String TASK = "btask_vp_" + "3".repeat(32);
    private static final String PREVIEW = "vpreview_" + "4".repeat(32);
    private final SingleConnectionDataSource source = new SingleConnectionDataSource("jdbc:sqlite::memory:", true);
    private final ImageStorageService storage = mock(ImageStorageService.class);
    private final BusinessTaskSseEventPublisher publisher = mock(BusinessTaskSseEventPublisher.class);
    private final ImageAssetManager assets = new ImageAssetManager();

    @BeforeEach
    void prepare() throws Exception {
        new ResourceDatabasePopulator(new ClassPathResource("db/voglander-sqlite.sql")).execute(source);
        var config = new MybatisConfiguration();
        config.setDatabaseId("sqlite");
        var pagination = new MybatisPlusInterceptor();
        pagination.addInnerInterceptor(new PaginationInnerInterceptor(DbType.SQLITE));
        var factory = new MybatisSqlSessionFactoryBean();
        factory.setDataSource(source);
        factory.setConfiguration(config);
        factory.setPlugins(pagination);
        factory.setMapperLocations(new ClassPathResource("mapper/ImageAssetMapper.xml"),
            new ClassPathResource("mapper/ImageAssetSourceMapper.xml"));
        var session = new SqlSessionTemplate(factory.getObject());
        setField(assets, "assetMapper", session.getMapper(ImageAssetMapper.class));
        setField(assets, "sourceMapper", session.getMapper(ImageAssetSourceMapper.class));
        setField(assets, "sseEventPublisher", publisher);
    }

    @AfterEach
    void close() {
        source.destroy();
    }

    @Test
    void modulePermissionsCannotRevealOrDeletePipelineEvidence() throws Exception {
        // Reuse the pinned missing-object workflow against an existing restricted asset.
        var replay = new ImageAssetWorkflowContractTest();
        var properties = new ImageProperties();
        var read = new ImageAssetReadService(assets, storage);
        var thumbnails = new ImageThumbnailService(read, new ImageThumbnailTransformer(), properties);
        try {
            String id = replay.cases.at("/9147899/1/path").asText().substring("/api/v1/images/".length());
            register(id, "VISION_PIPELINE", TASK);
            var lifecycle = new ImageAssetLifecycleService(assets, storage, TransactionOperations.withoutTransaction());
            var controller = new ImageAssetController(new ImageActorResolver(replay.auth), assets,
                new ImageAssetWebAssembler(), mock(ImageIngestService.class), lifecycle, storage, properties, read, thumbnails);
            replay.run(List.of(WorkflowReplay.advised(controller)), 9147899);
            assertEquals(9, replay.calls.size());
            assertEquals("AVAILABLE", assets.getByAssetId(id).getStatus());
            verifyNoInteractions(storage, publisher);
        } finally {
            thumbnails.close();
            replay.releaseWorkers();
        }
    }

    @Test
    void excludesTaskAndPreviewBeforePaginationButPreservesOlderAssets() {
        register("private", "VISION_PIPELINE", TASK);
        register("preview", "VISION_PIPELINE", PREVIEW);
        verifyNoInteractions(publisher);
        register("legacy", "VISION_PIPELINE", "btask_" + "5".repeat(32));
        register("other", "USER", TASK);
        var query = new ImageAssetQueryDTO();
        assertEquals(2, assets.statistics(null, null).getTotal());
        assertEquals(2, assets.getEnrichedPage(query, 1, 1).getTotal());
        assertEquals(List.of("other", "legacy"), assets.getEnrichedPage(query, 1, 20).getRecords().stream()
            .map(row -> row.getAsset().getAssetId()).toList());
        assertNull(assets.getEnrichedDetail("private"));
        assertNull(assets.getEnrichedDetail("preview"));
        assertNotNull(assets.getEnrichedDetail("legacy"));
        assertNotNull(assets.getEnrichedDetail("other"));
        query.setSourceTaskId(PREVIEW);
        assertEquals(0, assets.getEnrichedPage(query, 1, 20).getTotal());
    }

    private void register(String id, String type, String owner) {
        var frame = new ImageAssetDTO();
        frame.setAssetId(id);
        frame.setAssetName(id);
        frame.setOwnerType(type);
        frame.setOwnerId(owner);
        frame.setStorageKey("private/" + id);
        frame.setCapturedAt(LocalDateTime.of(2026, 12, 29, 1, 0, 2));
        frame.setChecksum("a".repeat(64));
        frame.setContentType("image/jpeg");
        frame.setImageFormat("JPEG");
        frame.setFileSize(8L);
        frame.setWidth(1);
        frame.setHeight(1);
        var origin = new ImageAssetSourceDTO();
        origin.setAssetId(id);
        origin.setSourceTaskId(owner);
        origin.setSourceType("VISION_FRAME");
        origin.setSourceSystem("VOGLANDER_VISION_RUNTIME");
        origin.setSourceEntityType("VISION_FRAME");
        origin.setSourceEntityId("frame_" + id);
        assets.createWithSource(frame, origin);
    }
}
