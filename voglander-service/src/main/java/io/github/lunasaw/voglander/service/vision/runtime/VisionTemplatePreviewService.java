package io.github.lunasaw.voglander.service.vision.runtime;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.time.Instant;
import java.util.Base64;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;

import io.github.lunasaw.voglander.client.vision.VisionNodeExecutionContext;
import io.github.lunasaw.voglander.client.vision.VisionNodeInput;
import io.github.lunasaw.voglander.common.enums.vision.VisionStableErrorCode;
import io.github.lunasaw.voglander.intergration.wrapper.image.config.ImageProperties;
import io.github.lunasaw.voglander.service.image.ImageValidationService;
import io.github.lunasaw.voglander.service.vision.python.VisionImageAssetReadClient;
import io.github.lunasaw.voglander.service.vision.python.VisionPythonPersonNodeExecutor;
import io.github.lunasaw.voglander.service.vision.runtime.node.VisionZlmSnapshotNodeExecutor;
import lombok.RequiredArgsConstructor;

/** Direct single-frame path. No task, image record, checkpoint, state mutation or event reporter. */
@Service
@RequiredArgsConstructor
@ConditionalOnProperty(name = "voglander.vision-runtime.enabled", havingValue = "true")
public class VisionTemplatePreviewService {
    private final VisionTemplateService access;
    private final VisionPipelineBindings bindings;
    private final VisionZlmSnapshotNodeExecutor snapshot;
    private final Optional<VisionPythonPersonNodeExecutor> inference;
    private final VisionImageAssetReadClient images;
    private final ImageValidationService validation;
    private final ImageProperties limits;

    public record Preview(long observedTime, boolean hasPerson, long elapsedMs, double confidence, String imageBase64) { }

    public Preview preview(long actor, String release, String device, String channel) {
        long started = System.nanoTime();
        String initialGrant = access.requireUse(actor, release, device, channel);
        Runnable recheck = () -> {
            if (!initialGrant.equals(access.requireUse(actor, release, device, channel))) {
                throw VisionTemplateService.denied();
            }
        };
        access.requireOnline(device, channel);
        var plan = bindings.check(Long.toString(actor), release, device, channel, 5, 900).plan();
        var predictor = inference.orElseThrow(VisionTemplatePreviewService::unavailable);
        String id = "vpreview_" + UUID.randomUUID().toString().replace("-", "");
        var context = new VisionNodeExecutionContext(id, id, 1, id, Instant.now(),
            new VisionNodeExecutionContext.Source(device, channel),
            new VisionNodeExecutionContext.Orchestration(release, plan.graphSha256()), 1, Set.of());
        recheck.run();
        byte[] jpeg = capture(context);
        recheck.run();
        var result = images.withPreview(jpeg, grant -> predictor.execute(context,
            new VisionNodeInput(Map.of("imageAssetRef", grant.imageAssetRef(), "grant", grant), Map.of()), recheck));
        recheck.run();
        if (!result.success() || !(result.value("hasPerson") instanceof Boolean present)
            || !(result.value("confidence") instanceof Number confidence)
            || !(result.value("observedAt") instanceof String time)) throw unavailable();
        String encoded = Base64.getEncoder().encodeToString(jpeg);
        recheck.run();
        return new Preview(Instant.parse(time).toEpochMilli(), present,
            TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started), confidence.doubleValue(), encoded);
    }

    private byte[] capture(VisionNodeExecutionContext context) {
        var result = snapshot.execute(context, VisionNodeInput.empty());
        if (!(result.value("snapshot") instanceof VisionZlmSnapshotNodeExecutor.CapturedSnapshot captured)) {
            throw unavailable();
        }
        try (captured) {
            var content = captured.content();
            long max = Math.min(limits.getStorage().getMaxUploadBytes(), 20L * 1024 * 1024);
            if (content.contentLength() > max) throw unavailable();
            byte[] jpeg = content.inputStream().readNBytes((int) content.contentLength() + 1);
            if (jpeg.length != content.contentLength()) throw unavailable();
            validation.inspect(new ByteArrayInputStream(jpeg), jpeg.length, "image/jpeg", max,
                limits.getCollection().getMaxPixels());
            return jpeg;
        } catch (IOException failure) {
            throw unavailable();
        }
    }

    private static VisionRuntimeException unavailable() {
        return new VisionRuntimeException(VisionStableErrorCode.VISION_SOURCE_UNAVAILABLE);
    }
}
