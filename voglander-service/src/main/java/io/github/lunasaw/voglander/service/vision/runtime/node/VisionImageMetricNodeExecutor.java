package io.github.lunasaw.voglander.service.vision.runtime.node;

import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.math.BigInteger;
import java.time.Clock;
import java.util.Map;
import javax.imageio.ImageIO;
import javax.imageio.stream.MemoryCacheImageInputStream;

import io.github.lunasaw.voglander.client.vision.AssetReadClient;
import io.github.lunasaw.voglander.client.vision.ImageAccessGrant;
import io.github.lunasaw.voglander.client.vision.VisionNodeExecutionContext;
import io.github.lunasaw.voglander.client.vision.VisionNodeExecutor;
import io.github.lunasaw.voglander.client.vision.VisionNodeInput;
import io.github.lunasaw.voglander.client.vision.VisionNodeResult;
import io.github.lunasaw.voglander.common.constant.image.ImageConstant;
import io.github.lunasaw.voglander.common.enums.image.ImageFormatEnum;
import io.github.lunasaw.voglander.common.enums.vision.VisionStableErrorCode;
import io.github.lunasaw.voglander.intergration.wrapper.image.config.ImageProperties;

/** Reads only a controlled asset from this claim. Missing pixels are never a zero measurement. */
abstract class VisionImageMetricNodeExecutor implements VisionNodeExecutor {
    private final AssetReadClient assets;
    private final ImageProperties properties;
    private final String metric;

    VisionImageMetricNodeExecutor(AssetReadClient assets, ImageProperties properties, String metric) {
        this.assets = assets;
        this.properties = properties;
        this.metric = metric;
    }

    @Override public String kind() { return "image." + metric; }

    @Override public VisionNodeResult execute(VisionNodeExecutionContext context, VisionNodeInput input) {
        return execute(context, input, () -> { });
    }

    @Override public VisionNodeResult execute(VisionNodeExecutionContext context, VisionNodeInput input, Runnable checkActive) {
        if (!(input.values().get("imageAssetRef") instanceof String ref)
            || !(input.values().get("grant") instanceof ImageAccessGrant grant)
            || !ref.equals(grant.imageAssetRef()) || !input.config().isEmpty()) {
            return VisionNodeResult.failure(VisionStableErrorCode.VISION_PLUGIN_INPUT_INVALID, "invalid metric input");
        }
        if (grant.fencingToken() != context.fencingToken()) {
            return VisionNodeResult.failure(VisionStableErrorCode.VISION_FENCING_TOKEN_STALE, "invalid frame owner");
        }
        checkActive.run();
        var clock = Clock.systemUTC();
        if (!grant.isValid(clock)) return expired();
        BufferedImage image;
        try {
            image = decode(assets.read(ref, grant));
        } catch (IOException | RuntimeException failure) {
            return VisionNodeResult.failure(VisionStableErrorCode.VISION_ASSET_READ_FAILED, "frame is not readable");
        }
        try {
            int width = image.getWidth();
            int[] row = new int[width];
            long sum = 0;
            long squares = 0;
            boolean deviation = "contrast".equals(metric);
            for (int y = 0; y < image.getHeight(); y++) {
                if ((y & 31) == 0) {
                    checkActive.run();
                    if (!grant.isValid(clock)) return expired();
                }
                image.getRGB(0, y, width, 1, row, 0, width);
                for (int rgb : row) {
                    long luma = 299L * ((rgb >>> 16) & 255) + 587L * ((rgb >>> 8) & 255) + 114L * (rgb & 255);
                    sum += luma;
                    if (deviation) squares += luma * luma;
                }
            }
            long count = (long) width * image.getHeight();
            // Milli-luma sums fit in long for 40 MP. Form the variance numerator exactly even for flat images.
            double result = deviation ? Math.sqrt(BigInteger.valueOf(squares).multiply(BigInteger.valueOf(count))
                .subtract(BigInteger.valueOf(sum).pow(2)).doubleValue()) / (1000d * count) : sum / (1000d * count);
            checkActive.run();
            if (!grant.isValid(clock)) return expired();
            return VisionNodeResult.success(Map.of("metric", metric, "value", result, "observedAt", context.observedAt().toString()));
        } finally {
            image.flush();
        }
    }

    private BufferedImage decode(AssetReadClient.AssetBytes asset) throws IOException {
        byte[] bytes = asset.bytes();
        if (bytes.length > Math.min(20L * 1024 * 1024, properties.getStorage().getMaxUploadBytes())) {
            throw new IOException("oversized image");
        }
        try (var stream = new MemoryCacheImageInputStream(new ByteArrayInputStream(bytes))) {
            var readers = ImageIO.getImageReaders(stream);
            if (!readers.hasNext()) throw new IOException("unsupported image");
            var reader = readers.next();
            try {
                reader.setInput(stream, true, true);
                var format = ImageFormatEnum.fromReaderFormat(reader.getFormatName());
                int width = reader.getWidth(0);
                int height = reader.getHeight(0);
                long limit = Math.min(ImageConstant.DEFAULT_MAX_PIXELS, properties.getCollection().getMaxPixels());
                if (format == null || !format.getContentType().equalsIgnoreCase(asset.contentType())
                    || width < 1 || height < 1 || (long) width * height > limit) throw new IOException("invalid frame");
                var decoded = reader.read(0);
                if (decoded == null || decoded.getWidth() != width || decoded.getHeight() != height) {
                    throw new IOException("inconsistent frame dimensions");
                }
                return decoded;
            } finally {
                reader.dispose();
            }
        }
    }

    private static VisionNodeResult expired() {
        return VisionNodeResult.failure(VisionStableErrorCode.VISION_GRANT_EXPIRED, "expired frame");
    }
}
