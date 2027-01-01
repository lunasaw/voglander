package io.github.lunasaw.voglander.service.vision.runtime.node;

import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.time.Instant;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CancellationException;
import javax.imageio.ImageIO;

import org.junit.jupiter.api.Test;

import io.github.lunasaw.voglander.client.vision.AssetReadClient;
import io.github.lunasaw.voglander.client.vision.ImageAccessGrant;
import io.github.lunasaw.voglander.client.vision.VisionNodeExecutionContext;
import io.github.lunasaw.voglander.client.vision.VisionNodeInput;
import io.github.lunasaw.voglander.client.vision.VisionNodeResult;
import io.github.lunasaw.voglander.common.enums.vision.VisionStableErrorCode;
import io.github.lunasaw.voglander.intergration.wrapper.image.config.ImageProperties;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class VisionImageMetricTest {
    private final VisionNodeExecutionContext context = new VisionNodeExecutionContext("task", "exec", 2, "frame",
        Instant.parse("2026-12-31T16:00:00Z"), new VisionNodeExecutionContext.Source("camera", "channel"),
        new VisionNodeExecutionContext.Orchestration("release", "a".repeat(64)), 2, Set.of());
    private final ImageProperties properties = new ImageProperties();
    private final VisionNodeInput input = grant(2, Instant.now().plusSeconds(60));

    private static VisionNodeInput grant(int fence, Instant expires) {
        var grant = new ImageAccessGrant("asset", "grant_" + UUID.randomUUID(), expires, fence);
        return new VisionNodeInput(Map.of("imageAssetRef", grant.imageAssetRef(), "grant", grant), Map.of());
    }

    private static AssetReadClient pixels(int... colors) throws IOException {
        var image = new BufferedImage(colors.length, 1, BufferedImage.TYPE_INT_RGB);
        image.setRGB(0, 0, colors.length, 1, colors, 0, colors.length);
        var out = new ByteArrayOutputStream();
        assertTrue(ImageIO.write(image, "png", out));
        return (ref, grant) -> new AssetReadClient.AssetBytes(out.toByteArray(), "image/png", "a".repeat(64));
    }

    @Test
    void usesAllDecodedPixelsAndPopulationDeviation() throws IOException {
        assertEquals(0d, brightness(0).value("value"));
        assertEquals(255d, brightness(0xffffff).value("value"));
        assertEquals(76.245d, brightness(0xff0000).value("value"));
        assertEquals(127.5d, brightness(0, 0xffffff).value("value"));
        var contrast = new VisionContrastNodeExecutor(pixels(0, 0xffffff), properties).execute(context, input);
        assertEquals(127.5d, contrast.value("value"));
        assertEquals("contrast", contrast.value("metric"));
        assertEquals(0d, new VisionContrastNodeExecutor(pixels(0x407036, 0x407036), properties)
            .execute(context, input).value("value"));
        var output = new VisionMetricReporterNodeExecutor().execute(context, new VisionNodeInput(contrast.output(), Map.of()));
        assertEquals(Set.of("metric", "value", "observedAt"), output.output().keySet());
        assertEquals(context.observedAt().toString(), output.value("observedAt"));
    }

    private VisionNodeResult brightness(int... colors) throws IOException {
        return new VisionBrightnessNodeExecutor(pixels(colors), properties).execute(context, input);
    }

    @Test
    void comparesBeforeRoundingAndDoesNotPropagateImageGrants() throws IOException {
        var values = brightness(0xff0000).output();
        for (double threshold : new double[]{76.24, 76.245, 76.246}) {
            var filtered = new VisionMetricThresholdNodeExecutor().execute(context,
                new VisionNodeInput(values, Map.of("threshold", threshold)));
            var output = new VisionMetricReporterNodeExecutor().execute(context, new VisionNodeInput(filtered.output(), Map.of()));
            assertEquals("brightness", output.value("metric"));
            assertEquals(threshold > 76.245, output.value("belowThreshold"));
            assertEquals(Set.of("metric", "value", "threshold", "belowThreshold", "observedAt"), output.output().keySet());
        }
        assertFalse(new VisionMetricReporterNodeExecutor().execute(context, input).success());
        assertFalse(new VisionMetricThresholdNodeExecutor().execute(context, new VisionNodeInput(values,
            Map.of("threshold", Double.NaN))).success());
    }

    @Test
    void staleAndExpiredGrantsCannotReadOrProduceMeasurements() {
        var assets = mock(AssetReadClient.class);
        var executor = new VisionBrightnessNodeExecutor(assets, properties);
        var expired = executor.execute(context, grant(2, Instant.EPOCH));
        assertEquals(VisionStableErrorCode.VISION_GRANT_EXPIRED, expired.errorCode());
        assertEquals(VisionStableErrorCode.VISION_FENCING_TOKEN_STALE,
            executor.execute(context, grant(1, Instant.now().plusSeconds(60))).errorCode());
        assertThrows(CancellationException.class, () -> executor.execute(context, input, () -> {
            throw new CancellationException();
        }));
        verifyNoInteractions(assets);
    }

    @Test
    void malformedOversizeOrUnavailableFramesProduceNoMetric() throws IOException {
        properties.getCollection().setMaxPixels(1);
        assertTrue(brightness(0, 0).output().isEmpty());
        properties.getStorage().setMaxUploadBytes(1);
        assertTrue(brightness(0).output().isEmpty());
        var invalid = new VisionBrightnessNodeExecutor((ref, grant) ->
            new AssetReadClient.AssetBytes(new byte[]{1}, "image/png", "a".repeat(64)), properties);
        assertFalse(invalid.execute(context, input).success());
        var failed = new VisionContrastNodeExecutor((ref, grant) -> { throw new IOException("internal"); }, properties);
        var result = failed.execute(context, input);
        assertTrue(result.output().isEmpty());
        assertEquals(VisionStableErrorCode.VISION_ASSET_READ_FAILED, result.errorCode());
        assertFalse(result.diagnostic().contains("internal"));
    }
}
