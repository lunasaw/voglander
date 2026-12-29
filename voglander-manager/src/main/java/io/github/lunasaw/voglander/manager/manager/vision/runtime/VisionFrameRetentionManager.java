package io.github.lunasaw.voglander.manager.manager.vision.runtime;

import java.time.LocalDateTime;
import java.util.List;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionOperations;

import io.github.lunasaw.voglander.common.enums.vision.VisionRetentionStatusEnum;
import io.github.lunasaw.voglander.common.enums.vision.VisionStableErrorCode;
import io.github.lunasaw.voglander.manager.manager.ImageAssetManager;
import io.github.lunasaw.voglander.repository.mapper.vision.VisionAssetRetentionRequestMapper;
import io.github.lunasaw.voglander.repository.mapper.vision.VisionAssetRetentionRequestMapper.FrameWindow;

/** Coordinates request/asset CAS writes. No storage I/O runs inside a retention transaction. */
@Component
@ConditionalOnProperty(name = "voglander.vision-runtime.enabled", havingValue = "true")
public class VisionFrameRetentionManager {
    private static final int BATCH_SIZE = 64;
    private static final int MAX_ATTEMPTS = 3;
    private static final int STALE_SECONDS = 300;
    private static final String DELETE_FAILED = VisionStableErrorCode.VISION_FRAME_TTL_DELETE_FAILED.name();
    private static final String RETRY_FAILED = "VISION_FRAME_TTL_DELETE_RETRY_FAILED";
    private static final String DELETE_MANUAL = "VISION_FRAME_TTL_DELETE_MANUAL";

    private final VisionAssetRetentionRequestMapper mapper;
    private final ImageAssetManager assets;
    private final TransactionOperations transactions;

    public VisionFrameRetentionManager(VisionAssetRetentionRequestMapper mapper, ImageAssetManager assets,
        TransactionOperations transactions) {
        this.mapper = mapper;
        this.assets = assets;
        this.transactions = transactions;
    }

    public record Request(String id, int version, int attempts, boolean graceExpired) {}

    public record StorageScope(String provider, String node, String bucket) {}

    public record Frame(String assetId, String ownerId, String storageKey, int version, String failureCode) {}

    public List<Request> dueRequests(LocalDateTime now) {
        return mapper.selectDue(now.toString(), now.minusSeconds(STALE_SECONDS).toString(), BATCH_SIZE).stream()
            .map(row -> new Request(row.requestId(), row.version(), row.attemptCount(), row.graceExpired())).toList();
    }

    /** A committed request remains valid across task lease changes. Only its own version can advance it. */
    public VisionRetentionStatusEnum retain(Request request, LocalDateTime now) {
        String timestamp = now.toString();
        try {
            return transactions.execute(tx -> {
                if (mapper.claimRequest(request.id(), request.version(), timestamp) != 1) return null;
                if (mapper.promoteEvidence(request.id(), now) != 1
                    || mapper.completeRequest(request.id(), request.version() + 1, timestamp) != 1) {
                    throw new IllegalStateException("Evidence retention write rejected");
                }
                return VisionRetentionStatusEnum.SUCCEEDED;
            });
        } catch (RuntimeException failure) {
            // The promotion (including its PROCESSING claim) rolled back. Never overwrite a later winner.
            boolean manual = request.graceExpired() || request.attempts() + 1 >= MAX_ATTEMPTS;
            var next = manual ? VisionRetentionStatusEnum.MANUAL : VisionRetentionStatusEnum.PENDING;
            String retryAt = manual ? null : now.plusSeconds(request.attempts() == 0 ? 5 : 30).toString();
            return mapper.failRequest(request.id(), request.version(), next.name(), retryAt, timestamp) == 1 ? next : null;
        }
    }

    public List<Frame> expiredFrames(StorageScope scope, LocalDateTime now) {
        return mapper.selectExpired(window(scope, now), BATCH_SIZE).stream()
            .map(row -> new Frame(row.getAssetId(), row.getOwnerId(), row.getStorageKey(), row.getVersion(), row.getFailureCode()))
            .toList();
    }

    public boolean claimExpired(Frame frame, StorageScope scope, LocalDateTime now) {
        return mapper.claimExpired(window(scope, now), frame.assetId(), frame.version(), frame.ownerId(), frame.storageKey()) == 1;
    }

    public boolean finishDeletion(Frame frame, boolean removed, LocalDateTime now) {
        int claimedVersion = frame.version() + 1;
        if (removed) return assets.markDeleted(frame.assetId(), claimedVersion, now);
        // The image table has no retry counter. Persist the retry stage independently of its CAS version.
        String code = frame.failureCode() == null ? DELETE_FAILED
            : DELETE_FAILED.equals(frame.failureCode()) ? RETRY_FAILED : DELETE_MANUAL;
        return assets.markDeleteFailed(frame.assetId(), claimedVersion, code, "Expired frame deletion failed", now);
    }

    private static FrameWindow window(StorageScope scope, LocalDateTime now) {
        return new FrameWindow(scope.provider(), scope.node(), scope.bucket(), now,
            now.minusSeconds(30), now.minusSeconds(STALE_SECONDS));
    }
}
