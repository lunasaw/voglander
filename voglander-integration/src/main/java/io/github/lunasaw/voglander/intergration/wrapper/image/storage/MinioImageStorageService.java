package io.github.lunasaw.voglander.intergration.wrapper.image.storage;

import io.github.lunasaw.voglander.client.domain.image.*;
import io.github.lunasaw.voglander.client.service.image.ImageStorageService;
import io.minio.*;
import io.minio.errors.ErrorResponseException;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.function.BooleanSupplier;
import java.util.concurrent.TimeUnit;
import okhttp3.OkHttpClient;

/** Durable object-store provider; staging is bounded and local to the worker node. */
public final class MinioImageStorageService implements ImageStorageService {
    private final LocalImageStorageService staged;
    private final MinioClient client;
    private final String bucket;

    public MinioImageStorageService(Path stagingRoot, String worker, String endpoint, String bucket,
                                    String accessId, String secret) {
        if (endpoint.isBlank() || bucket.isBlank() || accessId.isBlank() || secret.isBlank()) {
            throw new IllegalArgumentException("MinIO endpoint, bucket and credentials are required");
        }
        this.staged = new LocalImageStorageService(stagingRoot, worker);
        this.bucket = bucket;
        this.client = MinioClient.builder().endpoint(endpoint).credentials(accessId, secret)
            .httpClient(new OkHttpClient.Builder().connectTimeout(3, TimeUnit.SECONDS)
                .readTimeout(8, TimeUnit.SECONDS).writeTimeout(8, TimeUnit.SECONDS)
                .callTimeout(12, TimeUnit.SECONDS).build()).build();
    }

    MinioImageStorageService(LocalImageStorageService staged, MinioClient client, String bucket) {
        this.staged = staged;
        this.client = client;
        this.bucket = bucket;
    }

    // Instance identity binds a receipt to this exact client and bucket without exposing either.
    private final class Version implements StoredImage.Generation {
        private final MinioImageStorageService origin = MinioImageStorageService.this;
        private final String name;
        private final String id;

        Version(String name, String id) {
            this.name = name;
            this.id = id;
        }
    }

    @Override public boolean isHealthy() {
        try {
            return client.bucketExists(BucketExistsArgs.builder().bucket(bucket).build());
        } catch (Exception exception) {
            return false;
        }
    }

    @Override public StagedImage stage(ImageStageCommand command, InputStream bytes) throws IOException {
        return staged.stage(command, bytes);
    }

    @Override public InputStream openStaged(String key) throws IOException {
        return staged.openStaged(key);
    }

    @Override public void discardStaged(String key) throws IOException {
        staged.discardStaged(key);
    }

    @Override public int sweepStaging(Duration ttl) throws IOException {
        return staged.sweepStaging(ttl);
    }

    @Override public StoredImage promote(ImagePromoteCommand cmd) throws IOException {
        String name = key(cmd.finalKey());
        if (exists(name)) throw new java.nio.file.FileAlreadyExistsException(name);
        try (InputStream bytes = openStaged(cmd.stagingKey())) {
            long size = staged.stagedSize(cmd.stagingKey());
            var write = client.putObject(PutObjectArgs.builder().bucket(bucket).object(name)
                .stream(bytes, size, -1).contentType("application/octet-stream").build());
            discardStaged(cmd.stagingKey());
            String id = write.versionId();
            Version version = id == null || id.isBlank() || "null".equalsIgnoreCase(id.trim())
                ? null : new Version(name, id);
            return new StoredImage(name, size, version);
        } catch (Exception exception) {
            throw wrap(exception);
        }
    }

    @Override public ImageContent open(String name) throws IOException {
        try {
            var info = client.statObject(StatObjectArgs.builder().bucket(bucket).object(key(name)).build());
            return new ImageContent(client.getObject(GetObjectArgs.builder().bucket(bucket).object(name).build()), info.size());
        } catch (Exception exception) {
            if (missing(exception)) throw new java.nio.file.NoSuchFileException(name);
            throw wrap(exception);
        }
    }

    @Override public boolean exists(String name) throws IOException {
        try {
            client.statObject(StatObjectArgs.builder().bucket(bucket).object(key(name)).build());
            return true;
        } catch (Exception exception) {
            if (missing(exception)) return false;
            throw wrap(exception);
        }
    }

    @Override public boolean missingForReconciliation(String name) throws IOException {
        try {
            client.statObject(StatObjectArgs.builder().bucket(bucket).object(key(name)).build());
            return false;
        } catch (Exception exception) {
            if (exception instanceof ErrorResponseException error
                && Set.of("NoSuchKey", "NoSuchObject").contains(error.errorResponse().code())) return true;
            throw wrap(exception);
        }
    }

    @Override public boolean delete(String name) throws IOException {
        try {
            client.removeObject(RemoveObjectArgs.builder().bucket(bucket).object(key(name)).build());
            return true;
        } catch (Exception exception) {
            throw wrap(exception);
        }
    }

    @Override public Set<String> listFinalKeys() throws IOException {
        Set<String> keys = new LinkedHashSet<>();
        try {
            for (var item : client.listObjects(ListObjectsArgs.builder().bucket(bucket).prefix("images/").recursive(true).build())) {
                var value = item.get();
                if (!value.isDir()) keys.add(value.objectName());
            }
            return keys;
        } catch (Exception exception) {
            throw wrap(exception);
        }
    }

    @Override public Instant currentGenerationTime(StoredImage image) throws IOException {
        if (!(image.generation() instanceof Version version) || version.origin != this
            || !version.name.equals(image.storageKey())) return null;
        try {
            Instant modified = null;
            for (var result : versions(version.name)) {
                var item = result.get();
                if (!version.name.equals(item.objectName())) continue;
                // A delete marker or any history could expose a different object after removal.
                if (modified != null || !item.isLatest() || item.isDir() || item.isDeleteMarker()
                    || !version.id.equals(item.versionId()) || item.size() != image.fileSize()
                    || item.lastModified() == null) return null;
                modified = item.lastModified().toInstant();
            }
            return modified;
        } catch (Exception exception) {
            throw wrap(exception);
        }
    }

    @Override public boolean deleteGeneration(StoredImage image, Instant modified,
        BooleanSupplier stillUnreferenced) throws IOException {
        if (modified == null || !modified.equals(currentGenerationTime(image))) return false;
        if (!stillUnreferenced.getAsBoolean()) return false;
        var version = (Version) image.generation();
        try {
            client.removeObject(RemoveObjectArgs.builder().bucket(bucket).object(version.name)
                .versionId(version.id).build());
            for (var result : versions(version.name)) {
                if (version.name.equals(result.get().objectName())) return false;
            }
            return true;
        } catch (Exception exception) {
            throw wrap(exception);
        }
    }

    private Iterable<Result<io.minio.messages.Item>> versions(String name) {
        return client.listObjects(ListObjectsArgs.builder().bucket(bucket).prefix(name)
            .recursive(true).includeVersions(true).build());
    }

    private static String key(String value) throws IOException {
        if (value == null || !value.matches("images/[A-Za-z0-9_./-]{1,500}") || value.contains("..") || value.contains("//")
            || value.endsWith("/")) throw new IOException("Invalid object key");
        return value;
    }

    private static boolean missing(Exception e) {
        return e instanceof ErrorResponseException response && Set.of("NoSuchKey", "NoSuchObject", "NotFound")
            .contains(response.errorResponse().code());
    }

    private static IOException wrap(Exception e) {
        return e instanceof IOException io ? io : new IOException("MinIO storage operation failed", e);
    }
}
