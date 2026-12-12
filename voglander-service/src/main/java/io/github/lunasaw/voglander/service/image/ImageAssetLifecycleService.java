package io.github.lunasaw.voglander.service.image;

import java.io.IOException;
import java.time.LocalDateTime;
import java.util.Objects;

import org.springframework.stereotype.Service;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.transaction.support.TransactionOperations;

import io.github.lunasaw.voglander.client.service.image.ImageStorageService;
import io.github.lunasaw.voglander.common.enums.image.ImageAssetStatusEnum;
import io.github.lunasaw.voglander.common.exception.ServiceException;
import io.github.lunasaw.voglander.common.exception.ServiceExceptionEnum;
import io.github.lunasaw.voglander.manager.domaon.dto.image.ImageAssetDTO;
import io.github.lunasaw.voglander.manager.manager.ImageAssetManager;

/** Provider-aware, CAS-protected image deletion lifecycle. */
@Service
@ConditionalOnProperty(prefix = "voglander.image", name = "enabled", havingValue = "true", matchIfMissing = true)
public class ImageAssetLifecycleService {
    private final ImageAssetManager assetManager;
    private final ImageStorageService storage;
    private final TransactionOperations transactions;

    public ImageAssetLifecycleService(ImageAssetManager assetManager, ImageStorageService storage,
        TransactionOperations transactions) {
        this.assetManager = Objects.requireNonNull(assetManager, "assetManager");
        this.storage = Objects.requireNonNull(storage, "storage");
        this.transactions = Objects.requireNonNull(transactions, "transactions");
    }

    public boolean delete(String assetId, String ownerType, String ownerId) {
        return deleteInternal(assetId, ownerType, ownerId, false);
    }

    public boolean retryDelete(String assetId, String ownerType, String ownerId) {
        return deleteInternal(assetId, ownerType, ownerId, true);
    }

    private boolean deleteInternal(String assetId, String ownerType, String ownerId, boolean retry) {
        // A provider failure is a durable outcome. Report it only after committing DELETE_FAILED.
        boolean deleted = transactions.execute(status -> deleteInTransaction(assetId, ownerType, ownerId, retry));
        if (!deleted) {
            throw new ServiceException(ServiceExceptionEnum.IMAGE_STORAGE_DELETE_FAILED);
        }
        return true;
    }

    private boolean deleteInTransaction(String assetId, String ownerType, String ownerId, boolean retry) {
        ImageAssetDTO asset = assetManager.getByAssetId(assetId, ownerType, ownerId);
        if (asset == null) throw new ServiceException(ServiceExceptionEnum.IMAGE_ASSET_NOT_FOUND);
        String status = asset.getStatus();
        if (ImageAssetStatusEnum.DELETED.name().equals(status)) return true;
        if (ImageAssetStatusEnum.DELETING.name().equals(status) && !retry) return true;
        if (retry && !ImageAssetStatusEnum.DELETE_FAILED.name().equals(status)) {
            throw new ServiceException(ServiceExceptionEnum.IMAGE_ASSET_STATE_CONFLICT);
        }
        int version = asset.getVersion() == null ? 0 : asset.getVersion();
        LocalDateTime now = LocalDateTime.now();
        if (!assetManager.markDeleting(assetId, version, now)) {
            ImageAssetDTO current = assetManager.getByAssetId(assetId, ownerType, ownerId);
            if (current != null && ImageAssetStatusEnum.DELETED.name().equals(current.getStatus())) return true;
            throw new ServiceException(ServiceExceptionEnum.IMAGE_ASSET_STATE_CONFLICT);
        }
        ImageAssetDTO deleting = assetManager.getByAssetId(assetId);
        if (deleting == null || !ImageAssetStatusEnum.DELETING.name().equals(deleting.getStatus())
            || !Objects.equals(deleting.getVersion(), version + 1)) {
            throw new ServiceException(ServiceExceptionEnum.IMAGE_ASSET_STATE_CONFLICT);
        }

        boolean removed;
        try {
            // An already absent object is a successful deletion, including after a database rollback.
            removed = storage.delete(deleting.getStorageKey()) || !storage.exists(deleting.getStorageKey());
        } catch (IOException | RuntimeException providerFailure) {
            removed = false;
        }
        boolean changed = removed
            ? assetManager.markDeleted(assetId, deleting.getVersion(), LocalDateTime.now())
            : assetManager.markDeleteFailed(assetId, deleting.getVersion(), "STORAGE_DELETE_FAILED",
                "provider deletion failed", LocalDateTime.now());
        if (!changed) {
            throw new ServiceException(ServiceExceptionEnum.IMAGE_ASSET_STATE_CONFLICT);
        }
        return removed;
    }
}
