package io.github.lunasaw.voglander.service.live;

import java.util.List;
import java.util.Objects;
import java.util.Set;

import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import io.github.lunasaw.voglander.common.constant.image.ImageConstant;
import io.github.lunasaw.voglander.common.constant.media.MediaSessionConstant;
import io.github.lunasaw.voglander.manager.domaon.dto.MediaSessionDTO;
import io.github.lunasaw.voglander.manager.manager.BizTaskExecutionManager;
import io.github.lunasaw.voglander.manager.manager.BizTaskManager;
import io.github.lunasaw.voglander.manager.manager.ImageCollectionConfigManager;
import io.github.lunasaw.voglander.repository.cache.redis.RedisLockUtil.Fence;
import io.github.lunasaw.voglander.service.live.dto.LivePlayDTO;
import io.github.lunasaw.voglander.service.live.dto.LiveStartDTO;
import lombok.RequiredArgsConstructor;

/** Internal ownership of a single reference. Neither task lease tokens nor media URLs enter the registry receipt. */
@Service
@RequiredArgsConstructor
public class CaptureReferences {
    private final BizTaskManager tasks;
    private final BizTaskExecutionManager executions;
    private final ImageCollectionConfigManager configurations;
    private static final Set<String> ENDED = Set.of("RETRY_WAIT", "SUCCEEDED", "FAILED", "CANCELLED");

    public record Owner(String taskId, String executionId, int attempt) {}

    public record Receipt(Owner owner, String streamId, long rowId, String callId, String node,
                          String generation, String acquisition) {
        public boolean matches(MediaSessionDTO row, LiveSessionInfo info) {
            return owner != null && owner.attempt > 0 && StringUtils.hasText(owner.taskId)
                && StringUtils.hasText(owner.executionId) && StringUtils.hasText(acquisition)
                && row != null && info != null && Objects.equals(rowId, row.getId())
                && streamId.equals(row.getStreamId()) && MediaSessionConstant.Type.PLAY.equals(row.getSessionType())
                && MediaSessionConstant.Type.PLAY.equals(info.getSessionType())
                && Objects.equals(MediaSessionConstant.Status.ACTIVE, info.getStatus())
                && (Objects.equals(MediaSessionConstant.Status.ACTIVE, row.getStatus())
                    || Objects.equals(MediaSessionConstant.Status.INVITING, row.getStatus()))
                && StringUtils.hasText(callId) && !streamId.equals(callId)
                && callId.equals(row.getCallId()) && callId.equals(info.getCallId())
                && StringUtils.hasText(node) && node.equals(row.getNodeServerId()) && node.equals(info.getNodeServerId())
                && StringUtils.hasText(generation) && generation.equals(info.getEstablishmentId());
        }
    }

    public record Borrowed(LivePlayDTO play, LiveSessionInfo session, Runnable release) {}

    public interface Source extends MediaPlayService {
        Borrowed borrow(LiveStartDTO dto, Owner owner);
    }

    public interface Registry extends LiveStreamRegistry.Establishment {
        long acquireCapture(Receipt receipt, Snapshot previous, LiveSessionInfo first, Fence fence, long ttl);
        long releaseCapture(Receipt receipt, Snapshot current, Fence fence, long ttl, int pendingSeconds);
        List<Receipt> captures(String streamId);
        default Receipt findReceipt(String streamId, String acquisition) {
            throw new UnsupportedOperationException("不支持按持有凭据核实引用");
        }
    }

    /** A timeout or a cancellation request alone proves nothing. Only committed transitions revoke a claim. */
    public boolean retired(Owner owner, MediaSessionDTO row) {
        // Plan references span many task attempts. Only the durable recording generation may retire them.
        if ("recording-plan".equals(owner.taskId())) return false;
        var execution = executions.getForClaim(owner.executionId);
        if (execution == null || !owner.executionId.equals(execution.getExecutionId())
            || !owner.taskId.equals(execution.getTaskId()) || execution.getAttemptCount() == null
            || execution.getAttemptCount() < owner.attempt || execution.getState() == null) return false;
        if ("RUNNING".equals(execution.getState())) {
            if (execution.getAttemptCount() == owner.attempt) return false;
        } else if (!ENDED.contains(execution.getState()) || execution.getClaimToken() != null
            || execution.getWorkerNode() != null || execution.getLeaseUntil() != null) return false;

        var task = tasks.getForExecution(owner.taskId);
        if (task == null || !owner.taskId.equals(task.getTaskId())
            || !ImageConstant.TASK_TYPE_IMAGE_COLLECTION.equals(task.getTaskType())) return false;
        var config = configurations.getByTaskId(owner.taskId);
        return config != null && owner.taskId.equals(config.getTaskId())
            && StringUtils.hasText(row.getDeviceId()) && row.getDeviceId().equals(config.getDeviceId())
            && StringUtils.hasText(row.getChannelId()) && row.getChannelId().equals(config.getChannelId());
    }
}
