package io.github.lunasaw.voglander.manager.manager;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.verify;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.LongStream;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import org.apache.ibatis.builder.MapperBuilderAssistant;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mock;
import org.mockito.ArgumentCaptor;
import org.mockito.MockitoAnnotations;
import org.springframework.test.util.ReflectionTestUtils;

import io.github.lunasaw.voglander.manager.assembler.ImageAssetAssembler;
import io.github.lunasaw.voglander.manager.domaon.dto.image.ImageAssetDTO;
import io.github.lunasaw.voglander.manager.domaon.dto.image.ImageAssetCreateResultDTO;
import io.github.lunasaw.voglander.manager.domaon.dto.image.ImageAssetSourceDTO;
import io.github.lunasaw.voglander.manager.service.ImageAssetService;
import io.github.lunasaw.voglander.manager.service.ImageAssetSourceService;
import io.github.lunasaw.voglander.repository.entity.ImageAssetDO;
import io.github.lunasaw.voglander.repository.entity.ImageAssetSourceDO;
import io.github.lunasaw.voglander.repository.mapper.ImageAssetMapper;
import io.github.lunasaw.voglander.repository.mapper.ImageAssetSourceMapper;

class ImageAssetManagerTest {
    @Mock private ImageAssetService assetService;
    @Mock private ImageAssetSourceService sourceService;
    @Mock private ImageAssetMapper assetMapper;
    @Mock private ImageAssetSourceMapper sourceMapper;
    @Mock private BusinessTaskSseEventPublisher publisher;
    private ImageAssetManager manager;

    @BeforeEach
    void setUp() {
        MockitoAnnotations.openMocks(this);
        manager = new ImageAssetManager();
        ReflectionTestUtils.setField(manager, "assetService", assetService);
        ReflectionTestUtils.setField(manager, "sourceService", sourceService);
        ReflectionTestUtils.setField(manager, "assetMapper", assetMapper);
        ReflectionTestUtils.setField(manager, "sourceMapper", sourceMapper);
        ReflectionTestUtils.setField(manager, "sseEventPublisher", publisher);
    }

    private static void initializeImageColumns() {
        if (TableInfoHelper.getTableInfo(ImageAssetDO.class) == null) {
            TableInfoHelper.initTableInfo(new MapperBuilderAssistant(new MybatisConfiguration(), "mock"), ImageAssetDO.class);
        }
    }

    @Test
    void inventoryTraversesMultiplePagesAndRejectsBrokenCursors() {
        initializeImageColumns();
        var rows = LongStream.rangeClosed(1, 2001).mapToObj(id -> {
            var row = new ImageAssetDO();
            row.setId(id);
            row.setStorageKey("images/" + id);
            row.setStatus("DELETED");
            return row;
        }).toList();
        for (int count : List.of(0, 1000, 1001, 2001)) {
            var visits = new ArrayList<ImageAssetDTO>();
            var offset = new java.util.concurrent.atomic.AtomicInteger();
            org.mockito.Mockito.doAnswer(call -> {
                Page<ImageAssetDO> page = call.getArgument(0);
                assertEquals(1L, page.getCurrent());
                assertFalse(page.searchCount());
                LambdaQueryWrapper<ImageAssetDO> query = call.getArgument(1);
                String clause = query.getSqlSegment();
                if (page.getSize() == 1) {
                    assertTrue(clause.endsWith("ORDER BY id DESC"));
                    return page.setRecords(count == 0 ? List.of() : List.of(rows.get(count - 1)));
                }
                assertTrue(clause.endsWith("ORDER BY id ASC") && clause.contains("id <="));
                assertFalse(clause.contains("status"));
                assertEquals(offset.get() > 0, clause.contains("id >"));
                assertTrue(query.getParamNameValuePairs().containsValue((long) count));
                assertEquals(1000L, page.getSize());
                int start = offset.getAndAdd(1000);
                return page.setRecords(rows.subList(start, Math.min(count, start + 1000)));
            }).when(assetMapper).selectPage(any(), any());
            manager.visitStorageInventory(visits::add);
            assertEquals(count, visits.size());
            if (count > 0) {
                assertEquals("DELETED", visits.get(0).getStatus());
                assertEquals("images/" + count, visits.get(count - 1).getStorageKey());
            }
        }
        for (List<ImageAssetDO> invalid : List.of(List.<ImageAssetDO>of(), List.of(rows.get(0), rows.get(0)),
            List.of(rows.get(2)), List.of(new ImageAssetDO()))) {
            org.mockito.Mockito.doReturn(new Page<ImageAssetDO>().setRecords(List.of(rows.get(1))),
                new Page<ImageAssetDO>().setRecords(invalid)).when(assetMapper).selectPage(any(), any());
            assertThrows(IllegalStateException.class, () -> manager.visitStorageInventory(row -> {}));
        }
    }

    @Test
    void rechecksEmptyAndChunkedKeysAndVetoesMatchingReferences() {
        initializeImageColumns();
        var row = new ImageAssetDO();
        row.setStorageKey("images/late");
        var keys = new java.util.HashSet<String>();
        assertEquals(java.util.Set.of(), manager.registeredStorageKeys(keys));
        for (int i = 0; i < 1000; i++) keys.add("images/" + i);
        keys.add(row.getStorageKey());
        when(assetMapper.selectList(any())).thenReturn(List.of(row));
        assertEquals(java.util.Set.of("images/late"), manager.registeredStorageKeys(keys));
        verify(assetMapper, org.mockito.Mockito.times(3)).selectList(any());
        when(assetMapper.exists(any())).thenReturn(true);
        assertTrue(manager.hasStorageReference(row.getStorageKey(), "img_1"));
    }

    @Test
    void createWithSourceUsesInsertAsTheFirstDatabaseOperation() {
        ImageAssetDO existing = new ImageAssetDO(); existing.setAssetId("img_existing"); existing.setAssetName("old");
        when(assetMapper.insertIfAbsent(any())).thenReturn(0);
        when(sourceMapper.selectByAssetId("img_existing")).thenReturn(ImageAssetAssembler.toDO(validSource("img_existing")));
        ImageAssetDTO asset = validAsset("img_existing");
        asset.setIdempotencyKey("same-key");
        existing.setIdempotencyKey("same-key");
        when(assetMapper.selectByIdempotency("USER", "7", "same-key")).thenReturn(existing);
        ImageAssetSourceDTO source = validSource("img_existing");

        ImageAssetCreateResultDTO result = manager.createWithSource(asset, source);

        assertEquals("img_existing", result.getAcceptedAsset().getAssetId());
        assertEquals(false, result.isCreated());
        verify(assetMapper).insertIfAbsent(any());
        verify(assetMapper, never()).selectByAssetId(any());
        verify(sourceMapper, never()).insertIfAbsent(any());
    }

    @Test
    void createWithSourceSetsSafeDefaultsAndWritesBothFacts() {
        when(assetMapper.selectByAssetId("img_new")).thenReturn(null);
        when(assetMapper.insertIfAbsent(any())).thenReturn(1);
        when(sourceMapper.insertIfAbsent(any())).thenReturn(1);
        ImageAssetDTO asset = validAsset("img_new"); ImageAssetSourceDTO source = validSource("img_new");

        ImageAssetCreateResultDTO result = manager.createWithSource(asset, source);

        assertEquals(true, result.isCreated());
        assertEquals("AVAILABLE", result.getAcceptedAsset().getStatus());
        assertEquals("PERMANENT", result.getAcceptedAsset().getRetentionPolicy());
        assertEquals("SHA256", result.getAcceptedAsset().getChecksumAlgorithm());
        assertEquals("img_new", result.getAcceptedSource().getAssetId());
        verify(assetMapper).insertIfAbsent(any()); verify(sourceMapper).insertIfAbsent(any());
        ArgumentCaptor<io.github.lunasaw.voglander.common.event.BusinessTaskSseEvent> event = ArgumentCaptor.forClass(io.github.lunasaw.voglander.common.event.BusinessTaskSseEvent.class);
        verify(publisher).publish(event.capture());
        assertEquals("image.asset.created", event.getValue().getTopic());
    }

    @Test
    void idempotencyInsertRaceReturnsAuthoritativeWinnerAndSource() {
        ImageAssetDTO loser = validAsset("img_loser");
        loser.setIdempotencyKey("same-key");
        ImageAssetSourceDTO loserSource = validSource("img_loser");
        ImageAssetDO winner = ImageAssetAssembler.toDO(validAsset("img_winner"));
        winner.setIdempotencyKey("same-key");
        ImageAssetSourceDO winnerSource = ImageAssetAssembler.toDO(validSource("img_winner"));
        when(assetMapper.selectByIdempotency("USER", "7", "same-key")).thenReturn(winner);
        when(assetMapper.insertIfAbsent(any())).thenReturn(0);
        when(sourceMapper.selectByAssetId("img_winner")).thenReturn(winnerSource);

        ImageAssetCreateResultDTO result = manager.createWithSource(loser, loserSource);

        assertEquals(false, result.isCreated());
        assertEquals("img_winner", result.getAcceptedAsset().getAssetId());
        assertEquals("img_winner", result.getAcceptedSource().getAssetId());
        verify(sourceMapper, never()).insertIfAbsent(any());
    }

    @Test
    void ignoredInsertWithoutAuthoritativeWinnerFailsInsteadOfReturningNull() {
        when(assetMapper.insertIfAbsent(any())).thenReturn(0);

        assertThrows(IllegalStateException.class,
            () -> manager.createWithSource(validAsset("img_new"), validSource("img_new")));
    }

    @Test
    void compareAndSetDeleteTransitionsDelegateToConditionalMapper() {
        ImageAssetDO asset = new ImageAssetDO(); asset.setAssetId("img_1"); asset.setStatus("AVAILABLE"); asset.setVersion(1);
        when(assetMapper.selectByAssetId("img_1")).thenReturn(asset);
        when(assetMapper.markDeleting("img_1", 0, LocalDateTime.MIN)).thenReturn(1);
        when(assetMapper.markDeleted("img_1", 1, LocalDateTime.MIN, LocalDateTime.MIN)).thenReturn(1);
        when(assetMapper.markDeleteFailed("img_1", 1, "FAILED", "safe", LocalDateTime.MIN)).thenReturn(1);
        assertEquals(true, manager.markDeleting("img_1", 0, LocalDateTime.MIN));
        assertEquals(true, manager.markDeleted("img_1", 1, LocalDateTime.MIN));
        assertEquals(true, manager.markDeleteFailed("img_1", 1, "FAILED", "safe", LocalDateTime.MIN));
        ArgumentCaptor<io.github.lunasaw.voglander.common.event.BusinessTaskSseEvent> events = ArgumentCaptor.forClass(io.github.lunasaw.voglander.common.event.BusinessTaskSseEvent.class);
        verify(publisher, org.mockito.Mockito.atLeastOnce()).publish(events.capture());
        assertEquals(3, events.getAllValues().size());
        assertEquals("image.asset.deleting", events.getAllValues().get(0).getTopic());
        assertEquals("ASSET_DELETING", events.getAllValues().get(0).getEventType());
        assertEquals("image.asset.deleted", events.getAllValues().get(1).getTopic());
        assertEquals("ASSET_DELETED", events.getAllValues().get(1).getEventType());
        assertEquals("image.asset.deleted", events.getAllValues().get(2).getTopic());
        assertEquals("ASSET_DELETE_FAILED", events.getAllValues().get(2).getEventType());
    }

    @Test
    void statisticsUsesOneAccessScopeForEveryCounter() {
        when(assetMapper.countVisible("USER", "7", null, null)).thenReturn(4L);
        when(assetMapper.countVisible("USER", "7", "AVAILABLE", null)).thenReturn(3L);
        when(assetMapper.countVisible("USER", "7", "DELETE_FAILED", null)).thenReturn(1L);
        io.github.lunasaw.voglander.manager.domaon.dto.image.ImageAssetStatisticsDTO stats = manager.statistics("USER", "7");
        assertEquals(4L, stats.getTotal()); assertEquals(3L, stats.getAvailable()); assertEquals(1L, stats.getDeleteFailed());
        verify(assetMapper).countVisible("USER", "7", null, null);
        verify(assetMapper).countVisible("USER", "7", "AVAILABLE", null);
    }

    @Test
    void composedPagePropagatesRepositoryFailureInsteadOfReturningPartialData() {
        when(assetMapper.selectPageByCondition(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any()))
            .thenThrow(new IllegalStateException("query failed"));
        io.github.lunasaw.voglander.manager.domaon.dto.image.ImageAssetQueryDTO query =
            new io.github.lunasaw.voglander.manager.domaon.dto.image.ImageAssetQueryDTO();

        assertThrows(IllegalStateException.class, () -> manager.getPage(query, 1, 20));
    }

    @Test
    void sourceLookupSupportsAssetTaskAndExecutionIdentities() {
        ImageAssetSourceDO source = new ImageAssetSourceDO();
        source.setAssetId("img_1"); source.setSourceTaskId("btask_1"); source.setSourceExecutionId("bexec_1");
        when(sourceMapper.selectByAssetId("img_1")).thenReturn(source);
        when(sourceMapper.selectByTaskId("btask_1")).thenReturn(source);
        when(sourceMapper.selectByExecutionId("bexec_1")).thenReturn(source);

        assertEquals("img_1", manager.getSourceByAssetId("img_1").getAssetId());
        assertEquals("btask_1", manager.getSourceByTaskId("btask_1").getSourceTaskId());
        assertEquals("bexec_1", manager.getSourceByExecutionId("bexec_1").getSourceExecutionId());
    }

    private static ImageAssetDTO validAsset(String id) {
        ImageAssetDTO asset = new ImageAssetDTO(); asset.setAssetId(id); asset.setAssetName("image"); asset.setOwnerType("USER");
        asset.setOwnerId("7"); asset.setStorageKey("images/2026/01/01/" + id + ".jpg"); asset.setContentType("image/jpeg");
        asset.setImageFormat("JPEG"); asset.setFileSize(1L); asset.setWidth(1); asset.setHeight(1); asset.setChecksum("a");
        return asset;
    }

    private static ImageAssetSourceDTO validSource(String id) { ImageAssetSourceDTO source = new ImageAssetSourceDTO(); source.setAssetId(id); source.setSourceType("USER_UPLOAD"); return source; }
}
