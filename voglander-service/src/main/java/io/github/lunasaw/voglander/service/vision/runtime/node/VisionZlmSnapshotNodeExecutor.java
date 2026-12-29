package io.github.lunasaw.voglander.service.vision.runtime.node;

import java.io.IOException;
import java.util.Map;

import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import io.github.lunasaw.voglander.client.domain.image.MediaSnapshotCommand;
import io.github.lunasaw.voglander.client.domain.image.SnapshotContent;
import io.github.lunasaw.voglander.client.service.image.MediaSnapshotAdapter;
import io.github.lunasaw.voglander.client.vision.VisionNodeExecutionContext;
import io.github.lunasaw.voglander.client.vision.VisionNodeExecutor;
import io.github.lunasaw.voglander.client.vision.VisionNodeInput;
import io.github.lunasaw.voglander.client.vision.VisionNodeResult;
import io.github.lunasaw.voglander.common.enums.vision.VisionStableErrorCode;
import io.github.lunasaw.voglander.intergration.wrapper.image.config.ImageProperties;
import io.github.lunasaw.voglander.service.image.CaptureStreamLease;
import io.github.lunasaw.voglander.service.image.CaptureStreamLeaseService;

/** Captures one bounded frame through the existing media lease and ZLM adapter. */
@Component
@ConditionalOnProperty(name = "voglander.vision-runtime.enabled", havingValue = "true")
@ConditionalOnBean({CaptureStreamLeaseService.class, MediaSnapshotAdapter.class})
public final class VisionZlmSnapshotNodeExecutor implements VisionNodeExecutor {
    private final CaptureStreamLeaseService leases;
    private final MediaSnapshotAdapter snapshots;
    private final ImageProperties imageProperties;

    public VisionZlmSnapshotNodeExecutor(CaptureStreamLeaseService leases,
        MediaSnapshotAdapter snapshots, ImageProperties imageProperties) {
        this.leases = leases;
        this.snapshots = snapshots;
        this.imageProperties = imageProperties;
    }

    @Override public String kind() { return "zlm.getSnap"; }

    @Override public VisionNodeResult execute(VisionNodeExecutionContext context, VisionNodeInput input) {
        CaptureStreamLease lease = null;
        try {
            lease = leases.acquire(context.source().deviceId(), context.source().channelId());
            int timeout = input.config().get("timeoutSeconds") instanceof Number number
                ? number.intValue() : imageProperties.getSnapshot().getTimeoutSeconds();
            SnapshotContent content = snapshots.capture(MediaSnapshotCommand.forImageCollection(
                lease.getNodeServerId(), lease.getSnapshotUrl(), timeout));
            return VisionNodeResult.success(Map.of("snapshot", new CapturedSnapshot(lease, content),
                "capturedAt", content.capturedAt().toString()));
        } catch (IOException | RuntimeException failure) {
            if (lease != null) lease.close();
            return VisionNodeResult.failure(VisionStableErrorCode.VISION_SOURCE_UNAVAILABLE,
                "zlm snapshot unavailable");
        }
    }

    /** Carries both temporary snapshot cleanup and the media reference acquired for this frame. */
    public record CapturedSnapshot(CaptureStreamLease lease, SnapshotContent content) implements AutoCloseable {
        public CapturedSnapshot {
            if (lease == null || content == null) throw new IllegalArgumentException("captured snapshot is required");
        }

        @Override public void close() {
            try { content.close(); }
            catch (IOException ignored) { }
            finally { lease.close(); }
        }
    }
}
