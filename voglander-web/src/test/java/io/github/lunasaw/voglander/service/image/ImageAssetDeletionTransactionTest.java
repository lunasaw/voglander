package io.github.lunasaw.voglander.service.image;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.io.IOException;
import java.util.UUID;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import io.github.lunasaw.voglander.BaseAsyncTest;
import io.github.lunasaw.voglander.client.service.image.ImageStorageService;
import io.github.lunasaw.voglander.common.exception.ServiceException;
import io.github.lunasaw.voglander.common.exception.ServiceExceptionEnum;
import io.github.lunasaw.voglander.manager.manager.ImageAssetManager;

/** Each assertion reads after the service transaction has finished. */
class ImageAssetDeletionTransactionTest extends BaseAsyncTest {
    @Autowired private ImageAssetLifecycleService lifecycle;
    @Autowired private ImageAssetManager assets;
    @Autowired private JdbcTemplate db;
    @MockitoBean private ImageStorageService storage;

    private final String id = "delete_" + UUID.randomUUID().toString().replace("-", "");
    private final String key = "synthetic/" + id + ".jpg";

    @BeforeEach
    void seed() {
        for (String asset : new String[] {id, id + "_other"}) {
            db.update("""
                INSERT INTO tb_image_asset(asset_id,asset_name,storage_provider,storage_key,content_type,
                    image_format,file_size,width,height,checksum,captured_at,ingested_at,owner_type,owner_id)
                VALUES (?,?,'LOCAL',?,'image/jpeg','JPEG',1,1,1,'test',CURRENT_TIMESTAMP,CURRENT_TIMESTAMP,'USER','owner')
                """, asset, asset, "synthetic/" + asset + ".jpg");
        }
    }

    @AfterEach
    void cleanup() {
        db.execute("DROP TRIGGER IF EXISTS block_" + id);
        db.update("DELETE FROM tb_image_asset WHERE asset_id IN (?,?)", id, id + "_other");
    }

    @Test
    void providerFailuresCommitARecoverableStateAndRetryIsIdempotent() throws Exception {
        when(storage.delete(key)).thenThrow(new IOException("private/path")).thenReturn(false, true);
        when(storage.exists(key)).thenReturn(true);
        assertStorageFailure(() -> lifecycle.delete(id, "USER", "owner"), 2);
        assertStorageFailure(() -> lifecycle.retryDelete(id, "USER", "owner"), 4);

        assertTrue(lifecycle.retryDelete(id, "USER", "owner"));
        assertTrue(lifecycle.delete(id, "USER", "owner"));
        assertTrue(lifecycle.retryDelete(id, "USER", "owner"));
        assertStatus("DELETED", 6);
        assertNull(assets.getByAssetId(id).getFailureCode());
        assertNull(assets.getByAssetId(id).getFailureMessage());
        verify(storage, times(3)).delete(key);
        verify(storage).exists(key);
    }

    @Test
    void storageProbeExceptionAlsoCommitsFailure() throws Exception {
        when(storage.delete(key)).thenReturn(false);
        when(storage.exists(key)).thenThrow(new IllegalStateException("provider internals"));
        assertStorageFailure(() -> lifecycle.delete(id, "USER", "owner"), 2);
    }

    @Test
    void databaseFailureAfterStorageSuccessRollsBackAndMissingObjectCanBeReconciled() throws Exception {
        when(storage.delete(key)).thenReturn(true, false);
        when(storage.exists(key)).thenReturn(false);
        blockState("DELETED", "ABORT,'blocked'");
        assertThrows(DataAccessException.class, () -> lifecycle.delete(id, "USER", "owner"));
        assertStatus("AVAILABLE", 0);
        db.execute("DROP TRIGGER block_" + id);
        assertTrue(lifecycle.delete(id, "USER", "owner"));
        assertStatus("DELETED", 2);
    }

    @Test
    void losingEitherFinalCompareAndSetRollsBack() throws Exception {
        when(storage.delete(key)).thenReturn(true).thenThrow(new IOException("outage"));
        for (String state : new String[] {"DELETED", "DELETE_FAILED"}) {
            blockState(state, "IGNORE");
            ServiceException error = assertThrows(ServiceException.class, () -> lifecycle.delete(id, "USER", "owner"));
            assertEquals(ServiceExceptionEnum.IMAGE_ASSET_STATE_CONFLICT.getCode(), error.getCode());
            assertStatus("AVAILABLE", 0);
            db.execute("DROP TRIGGER block_" + id);
        }
    }

    @Test
    void forbiddenAndInvalidRetryDoNotTouchStorageOrState() {
        assertEquals(ServiceExceptionEnum.IMAGE_ASSET_NOT_FOUND.getCode(),
            assertThrows(ServiceException.class, () -> lifecycle.delete(id, "USER", "other")).getCode());
        assertEquals(ServiceExceptionEnum.IMAGE_ASSET_STATE_CONFLICT.getCode(),
            assertThrows(ServiceException.class, () -> lifecycle.retryDelete(id, "USER", "owner")).getCode());
        verifyNoInteractions(storage);
        assertStatus("AVAILABLE", 0);
    }

    private void blockState(String status, String failure) {
        db.execute("CREATE TRIGGER block_" + id + " BEFORE UPDATE ON tb_image_asset WHEN NEW.asset_id = '"
            + id + "' AND NEW.status = '" + status + "' BEGIN SELECT RAISE(" + failure + "); END");
    }

    private void assertStorageFailure(Runnable action, int version) {
        ServiceException error = assertThrows(ServiceException.class, action::run);
        assertEquals(ServiceExceptionEnum.IMAGE_STORAGE_DELETE_FAILED.getCode(), error.getCode());
        assertStatus("DELETE_FAILED", version);
        assertEquals("STORAGE_DELETE_FAILED", assets.getByAssetId(id).getFailureCode());
        assertEquals("provider deletion failed", assets.getByAssetId(id).getFailureMessage());
    }

    private void assertStatus(String status, int version) {
        assertEquals(status, assets.getByAssetId(id).getStatus());
        assertEquals(version, assets.getByAssetId(id).getVersion());
        assertEquals("AVAILABLE", assets.getByAssetId(id + "_other").getStatus());
        assertEquals(0, assets.getByAssetId(id + "_other").getVersion());
    }
}
