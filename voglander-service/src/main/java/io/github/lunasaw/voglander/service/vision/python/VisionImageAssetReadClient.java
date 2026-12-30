package io.github.lunasaw.voglander.service.vision.python;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.security.MessageDigest;
import java.time.Clock;
import java.util.HexFormat;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import io.github.lunasaw.voglander.client.domain.image.ImageContent;
import io.github.lunasaw.voglander.client.service.image.ImageStorageService;
import io.github.lunasaw.voglander.client.vision.AssetReadClient;
import io.github.lunasaw.voglander.client.vision.ImageAccessGrant;
import io.github.lunasaw.voglander.common.enums.image.ImageAssetStatusEnum;
import io.github.lunasaw.voglander.manager.domaon.dto.image.ImageAssetDTO;
import io.github.lunasaw.voglander.manager.manager.ImageAssetManager;

/** Reads only READY image assets through an opaque grant, never exposing provider paths. */
@Component
@ConditionalOnProperty(name = "voglander.vision-runtime.enabled", havingValue = "true")
public final class VisionImageAssetReadClient implements AssetReadClient {
    private final ImageAssetManager assets;
    private final ImageStorageService storage;
    private final Clock clock;
    private final ConcurrentHashMap<ImageAccessGrant, AssetBytes> previews = new ConcurrentHashMap<>();

    @Autowired
    public VisionImageAssetReadClient(ImageAssetManager assets, ImageStorageService storage) {
        this(assets, storage, Clock.systemUTC());
    }

    VisionImageAssetReadClient(ImageAssetManager assets, ImageStorageService storage, Clock clock) {
        this.assets = assets; this.storage = storage; this.clock = clock;
    }

    /** The in-process worker transport receives the same grant object. No preview is registered in storage. */
    public <T> T withPreview(byte[] jpeg, Function<ImageAccessGrant, T> operation) {
        var grant = new ImageAccessGrant("vpreview_" + UUID.randomUUID(), "grant_" + UUID.randomUUID(),
            clock.instant().plusSeconds(60), 1);
        try {
            String digest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(jpeg));
            previews.put(grant, new AssetBytes(jpeg, "image/jpeg", digest));
            return operation.apply(grant);
        } catch (java.security.NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 is required", impossible);
        } finally {
            previews.remove(grant);
        }
    }

    @Override
    public AssetBytes read(String imageAssetRef, ImageAccessGrant grant) throws IOException {
        if (imageAssetRef == null || grant == null || !imageAssetRef.equals(grant.imageAssetRef())
            || !grant.isValid(clock)) {
            throw new IOException("image grant is invalid or expired");
        }
        if (imageAssetRef.startsWith("vpreview_")) {
            var preview = previews.get(grant);
            if (preview == null) throw new java.io.FileNotFoundException("preview expired");
            return preview;
        }
        ImageAssetDTO asset = assets.getByAssetId(imageAssetRef);
        if (asset == null || !ImageAssetStatusEnum.AVAILABLE.name().equals(asset.getStatus())
            || asset.getStorageKey() == null || (asset.getExpiresAt() != null
            && !asset.getExpiresAt().atZone(java.time.ZoneId.systemDefault()).toInstant().isAfter(clock.instant()))) {
            throw new java.io.FileNotFoundException("image asset is not ready");
        }
        try (ImageContent content = storage.open(asset.getStorageKey())) {
            long max = Math.max(1, asset.getFileSize() == null ? 0 : asset.getFileSize());
            if (max > 20L * 1024 * 1024) throw new IOException("image asset is too large");
            byte[] bytes = readBounded(content.inputStream(), max);
            String sha = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
            if (asset.getChecksum() != null && !asset.getChecksum().equalsIgnoreCase(sha)) {
                throw new IOException("image asset checksum mismatch");
            }
            return new AssetBytes(bytes, asset.getContentType(), sha);
        } catch (java.security.NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 is required", impossible);
        }
    }

    private static byte[] readBounded(InputStream input, long max) throws IOException {
        ByteArrayOutputStream output = new ByteArrayOutputStream((int) Math.min(max, 8192));
        byte[] buffer = new byte[8192];
        long total = 0;
        for (int count; (count = input.read(buffer)) >= 0;) {
            total += count;
            if (total > max) throw new IOException("image asset exceeds its declared size");
            output.write(buffer, 0, count);
        }
        if (total == 0) throw new IOException("image asset is empty");
        return output.toByteArray();
    }
}
