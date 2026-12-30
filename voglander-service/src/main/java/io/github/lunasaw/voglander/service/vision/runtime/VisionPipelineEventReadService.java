package io.github.lunasaw.voglander.service.vision.runtime;

import java.io.IOException;
import java.time.Clock;
import java.time.Instant;
import java.util.UUID;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;

import io.github.lunasaw.voglander.client.vision.AssetReadClient;
import io.github.lunasaw.voglander.client.vision.ImageAccessGrant;
import io.github.lunasaw.voglander.common.exception.ServiceException;
import io.github.lunasaw.voglander.common.exception.ServiceExceptionEnum;
import io.github.lunasaw.voglander.manager.manager.vision.runtime.VisionPipelineEventReadManager;
import io.github.lunasaw.voglander.manager.manager.vision.runtime.VisionPipelineEventReadManager.Change;
import io.github.lunasaw.voglander.manager.manager.vision.runtime.VisionPipelineEventReadManager.Window;
import io.github.lunasaw.voglander.service.vision.plugin.events.VisionPluginEventReader;
import lombok.RequiredArgsConstructor;

@Service
@RequiredArgsConstructor
@ConditionalOnProperty(name = "voglander.vision-runtime.enabled", havingValue = "true")
public class VisionPipelineEventReadService {
    private final VisionPipelineEventReadManager events;
    private final VisionPipelineReviewAccess access;
    private final AssetReadClient images;

    public Window page(long actor, String taskId, int pageNum, int pageSize) {
        requireReview(actor, taskId);
        if (pageNum < 1 || pageSize < 1 || pageSize > 100) throw new ServiceException(ServiceExceptionEnum.PARAM_ERROR);
        var window = events.page(VisionReleaseService.SITE, taskId, (long) (pageNum - 1) * pageSize, pageSize);
        requireReview(actor, taskId);
        return window;
    }

    /** The short-lived grant stays inside the server. Never redirect a browser to the storage provider. */
    public byte[] original(long actor, String taskId, String eventId) throws IOException {
        Change event = requireReady(actor, taskId, eventId);
        var grant = new ImageAccessGrant(event.assetId(), "grant_" + UUID.randomUUID(),
            Instant.now().plusSeconds(60), event.attempt());
        var image = images.read(event.assetId(), grant);
        // Do not hold a database snapshot over I/O. Check for revocations and evidence changes before delivery.
        Change current = requireReady(actor, taskId, eventId);
        if (!current.equals(event) || !grant.isValid(Clock.systemUTC()) || !"image/jpeg".equals(image.contentType())) {
            throw new ServiceException(ServiceExceptionEnum.IMAGE_STORAGE_READ_FAILED);
        }
        return image.bytes();
    }

    private Change requireReady(long actor, String taskId, String eventId) {
        requireReview(actor, taskId);
        if (!VisionPluginEventReader.validId(eventId)) throw new ServiceException(ServiceExceptionEnum.IMAGE_ASSET_NOT_FOUND);
        var event = events.find(VisionReleaseService.SITE, taskId, eventId);
        if (event == null || event.assetId() == null) throw new ServiceException(ServiceExceptionEnum.IMAGE_ASSET_NOT_FOUND);
        return switch (event.status()) {
            case READY -> event;
            case PENDING -> throw new ServiceException(ServiceExceptionEnum.IMAGE_ASSET_STATE_CONFLICT);
            case EXPIRED -> throw new ServiceException(ServiceExceptionEnum.IMAGE_ASSET_GONE);
            case UNAVAILABLE -> throw new ServiceException(ServiceExceptionEnum.IMAGE_STORAGE_READ_FAILED);
        };
    }

    private void requireReview(long actor, String taskId) {
        if (!VisionPluginEventReader.validId(taskId) || !access.canReview(actor, taskId)) {
            throw new ServiceException(ServiceExceptionEnum.IMAGE_PERMISSION_DENIED);
        }
    }
}
