package io.github.lunasaw.voglander.client.domain.image;

/** Permanent provider reference returned after promotion. */
public final class StoredImage {
    /** Opaque, provider-issued identity of this exact write. */
    public interface Generation {}

    private final Generation generation;
    private final String storageKey;
    private final long fileSize;

    public StoredImage(String storageKey, long fileSize) {
        this(storageKey, fileSize, null);
    }

    public StoredImage(String storageKey, long fileSize, Generation generation) {
        this.generation = generation;
        if (storageKey == null || storageKey.trim().isEmpty()) {
            throw new IllegalArgumentException("storageKey must not be blank");
        }
        if (fileSize < 0) {
            throw new IllegalArgumentException("fileSize must not be negative");
        }
        this.storageKey = storageKey;
        this.fileSize = fileSize;
    }

    public Generation generation() {
        return generation;
    }

    public String storageKey() {
        return storageKey;
    }

    public long fileSize() {
        return fileSize;
    }
}
