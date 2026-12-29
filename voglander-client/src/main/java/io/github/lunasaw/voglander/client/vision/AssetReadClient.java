package io.github.lunasaw.voglander.client.vision;

import java.io.IOException;

/** Controlled asset read port. Implementations must never expose provider paths or credentials. */
public interface AssetReadClient {
    AssetBytes read(String imageAssetRef, ImageAccessGrant grant) throws IOException;

    record AssetBytes(byte[] bytes, String contentType, String sha256) {
        public AssetBytes {
            if (bytes == null || bytes.length == 0 || contentType == null || contentType.isBlank()
                || sha256 == null || !sha256.matches("[a-f0-9]{64}")) {
                throw new IllegalArgumentException("Invalid asset bytes");
            }
            bytes = bytes.clone();
        }
        @Override public byte[] bytes() { return bytes.clone(); }
    }
}
