package io.github.lunasaw.voglander.intergration.wrapper.image.zlm;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.HexFormat;
import java.util.Objects;

import org.springframework.stereotype.Component;

import io.github.lunasaw.voglander.client.domain.image.MediaSnapshotCommand;
import io.github.lunasaw.voglander.client.domain.image.SnapshotContent;
import io.github.lunasaw.voglander.client.service.image.MediaSnapshotAdapter;
import io.github.lunasaw.zlm.api.ZlmRestService;
import io.github.lunasaw.zlm.config.ZlmNode;
import io.github.lunasaw.zlm.entity.req.SnapshotReq;
import io.github.lunasaw.zlm.node.service.NodeService;

/** ZLM-backed snapshot adapter with strict temporary-file ownership. */
@Component
public class ZlmMediaSnapshotAdapter implements MediaSnapshotAdapter {

    // getSnap can return HTTP 200 with the bundled www/logo.png when FFmpeg fails.
    private static final int DEFAULT_SNAPSHOT_SIZE = 47_255;
    private static final String DEFAULT_SNAPSHOT_SHA256 =
        "6f65f2ae557b45827bb84f18b5bd2ccf3c12100061aaaa0cfcb3f04cb574bf2c";

    private final NodeService nodeService;

    public ZlmMediaSnapshotAdapter(NodeService nodeService) {
        this.nodeService = Objects.requireNonNull(nodeService, "nodeService");
    }

    @Override
    public SnapshotContent capture(MediaSnapshotCommand command) throws IOException {
        Objects.requireNonNull(command, "command");
        ZlmNode node;
        try {
            node = nodeService.getAvailableNode(command.nodeServerId());
        } catch (RuntimeException exception) {
            throw new IOException("ZLM snapshot node is unavailable", exception);
        }
        if (node == null || node.getHost() == null || node.getSecret() == null) {
            throw new IOException("ZLM snapshot node is unavailable");
        }
        Path temporary = Files.createTempFile("voglander-snapshot-", ".jpg").toAbsolutePath().normalize();
        Path canonical = temporary.toFile().getCanonicalFile().toPath();
        try {
            SnapshotReq request = new SnapshotReq();
            request.setUrl(command.snapshotUrl());
            request.setTimeoutSec(command.timeoutSeconds());
            request.setExpireSec(0);
            request.setSavePath(canonical.toString());
            String returned = ZlmRestService.getSnap(node.getHost(), node.getSecret(), request);
            long size = 0;
            if (returned != null && canonical.equals(Path.of(returned).toFile().getCanonicalFile().toPath())
                && Files.isRegularFile(canonical)) {
                size = Files.size(canonical);
            }
            if (size <= 0) {
                throw new IOException("ZLM snapshot response is empty or escaped temporary path");
            }
            if (command.rejectPlaceholder() && size == DEFAULT_SNAPSHOT_SIZE && isDefaultSnapshot(canonical)) {
                throw new IOException("ZLM returned its default snapshot placeholder");
            }
            InputStream input = Files.newInputStream(canonical);
            return new SnapshotContent(input, size, Instant.now(), () -> deleteQuietly(canonical));
        } catch (Exception exception) {
            deleteQuietly(canonical);
            if (exception instanceof IOException) throw (IOException) exception;
            throw new IOException("ZLM snapshot failed", exception);
        }
    }

    private static boolean isDefaultSnapshot(Path path) throws IOException, NoSuchAlgorithmException {
        // Bound the read even if the file changes, and leave the caller's stream at byte zero.
        try (InputStream probe = Files.newInputStream(path)) {
            byte[] content = probe.readNBytes(DEFAULT_SNAPSHOT_SIZE + 1);
            if (content.length != DEFAULT_SNAPSHOT_SIZE) return false;
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(content);
            return DEFAULT_SNAPSHOT_SHA256.equals(HexFormat.of().formatHex(digest));
        }
    }

    private static void deleteQuietly(Path path) {
        try {
            Files.deleteIfExists(path);
        } catch (IOException ignored) {
            // Cleanup is best effort; the original operation remains the source of truth.
        }
    }
}
