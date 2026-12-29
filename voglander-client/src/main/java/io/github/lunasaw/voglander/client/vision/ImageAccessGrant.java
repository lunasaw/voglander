package io.github.lunasaw.voglander.client.vision;

import java.time.Clock;
import java.time.Instant;
import java.util.Objects;
import java.util.regex.Pattern;

/** Opaque, short-lived permission to read one READY image asset. */
public final class ImageAccessGrant {
    private static final Pattern SAFE = Pattern.compile("[A-Za-z0-9_-]{16,256}");
    private final String imageAssetRef;
    private final String token;
    private final Instant expiresAt;
    private final long fencingToken;

    public ImageAccessGrant(String imageAssetRef, String token, Instant expiresAt, long fencingToken) {
        if (!safeRef(imageAssetRef) || token == null || !SAFE.matcher(token).matches()
            || expiresAt == null || fencingToken < 1) {
            throw new IllegalArgumentException("Invalid image access grant");
        }
        this.imageAssetRef = imageAssetRef;
        this.token = token;
        this.expiresAt = expiresAt;
        this.fencingToken = fencingToken;
    }

    public String imageAssetRef() { return imageAssetRef; }
    public String token() { return token; }
    public Instant expiresAt() { return expiresAt; }
    public long fencingToken() { return fencingToken; }
    public boolean isValid(Clock clock) {
        return expiresAt.isAfter(Objects.requireNonNull(clock, "clock").instant());
    }

    private static boolean safeRef(String value) {
        return value != null && value.length() <= 128 && value.matches("[A-Za-z0-9_-]{1,128}");
    }
}
